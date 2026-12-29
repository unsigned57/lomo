#!/usr/bin/env bash
# Diagnostic coverage report via JaCoCo runtime agent (report-only; never blocks on line %).
# Quality gates rely on black-box BDD scenarios + Detekt/architecture contracts instead of
# forcing host-JVM line coverage padding on Android UI/ViewModel/MockK code.
set -euo pipefail

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
read -r -a toolchain_test_modules <<< "${LOMO_KOTLIN_TEST_MODULE_ARGS:?xtask must provide LOMO_KOTLIN_TEST_MODULE_ARGS}"

JACOCO_VERSION="0.8.16"
JACOCO_AGENT_SHA256="37ae2f374ad77e85c59c6e5b46565226c3ac3cb460ac19de0bcb844ac2f43e33"
JACOCO_CLI_SHA256="1f2a806225623fbd9f53d1ee0e42a6975323de0adebe01c12fc464ed147d756a"
coverage_min_bound="${LOMO_COVERAGE_MIN_BOUND:-70}"
cache_root="${XDG_CACHE_HOME:-${HOME:?HOME must be set}/.cache}"
cache_dir="${LOMO_JACOCO_CACHE_DIR:-$cache_root/lomo/jacoco}"
agent_jar="$cache_dir/jacocoagent-${JACOCO_VERSION}.jar"
cli_jar="$cache_dir/jacococli-${JACOCO_VERSION}.jar"
generated_root="${LOMO_GENERATED_ROOT:-$repo_root/target/lomo}"
case "$generated_root" in
  /*) ;;
  *) generated_root="$repo_root/$generated_root" ;;
esac
work_dir="$generated_root/tmp/jacoco"
report_dir="${LOMO_REPORTS_DIR:-$repo_root/reports}/jacoco"
exec_file="$work_dir/jacoco.exec"
xml_report="$report_dir/coverage.xml"
html_report="$report_dir/html"
build_dir="${LOMO_COVERAGE_BUILD_DIR:-${LOMO_KOTLIN_BUILD_DIR:-${LOMO_GENERATED_ROOT:-$repo_root/target/lomo}/build/kotlin}}"
mkdir -p "$cache_dir" "$work_dir" "$report_dir"

verify_sha256() {
  local path="$1"
  local expected="$2"
  local actual
  actual="$(sha256sum "$path" | awk '{print $1}')"
  if [ "$actual" != "$expected" ]; then
    echo "kotlin-coverage-check: checksum mismatch for $path (expected $expected, got $actual)" >&2
    exit 1
  fi
}

download() {
  local url="$1"
  local dest="$2"
  local expected_sha256="$3"
  if [ ! -f "$dest" ]; then
    echo "kotlin-coverage-check: downloading $(basename "$dest")"
    curl -fsSL -o "$dest.partial" "$url" \
      || { rm -f "$dest.partial"; echo "kotlin-coverage-check: failed to download $url" >&2; exit 1; }
    verify_sha256 "$dest.partial" "$expected_sha256"
    mv "$dest.partial" "$dest"
  fi
  verify_sha256 "$dest" "$expected_sha256"
}

download "https://repo1.maven.org/maven2/org/jacoco/org.jacoco.agent/${JACOCO_VERSION}/org.jacoco.agent-${JACOCO_VERSION}-runtime.jar" "$agent_jar" "$JACOCO_AGENT_SHA256"
download "https://repo1.maven.org/maven2/org/jacoco/org.jacoco.cli/${JACOCO_VERSION}/org.jacoco.cli-${JACOCO_VERSION}-nodeps.jar" "$cli_jar" "$JACOCO_CLI_SHA256"

echo "kotlin-coverage-check: building modules"
"${LOMO_KOTLIN_WRAPPER:?xtask must provide LOMO_KOTLIN_WRAPPER}" --log-level=warn \
  build --build-dir "$build_dir"

rm -f "$exec_file" "$xml_report"
echo "kotlin-coverage-check: running host tests under JaCoCo agent"
had_java_tool_options=0
prev_java_tool_options=""
if [ "${JAVA_TOOL_OPTIONS+set}" = set ]; then
  had_java_tool_options=1
  prev_java_tool_options="$JAVA_TOOL_OPTIONS"
fi
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -javaagent:${agent_jar}=destfile=${exec_file},append=true,excludes=jdk.*:java.*:sun.*:com.sun.*:org.gradle.*:worker.org.gradle.*"
set +e
"$LOMO_KOTLIN_WRAPPER" --log-level=warn test "${toolchain_test_modules[@]}" --build-dir "$build_dir"
test_status=$?
set -e
if [ "$had_java_tool_options" -eq 1 ]; then
  export JAVA_TOOL_OPTIONS="$prev_java_tool_options"
else
  unset JAVA_TOOL_OPTIONS || true
fi

if [ ! -f "$exec_file" ] || [ ! -s "$exec_file" ]; then
  echo "kotlin-coverage-check: JaCoCo exec file missing or empty at $exec_file" >&2
  exit 1
fi

# Use only the variant tested by the host suite. Missing modules cannot shrink the denominator.
classfiles_args=()
sourcefiles_args=()
for arg in "${toolchain_test_modules[@]}"; do
  mod="${arg#--include-module=}"
  variant=jarAndroidDebug
  module_dir="$repo_root/apps/android/$mod"
  if [ "$mod" = detekt-rules ]; then
    variant=jarJvm
    module_dir="$repo_root/apps/android/quality/$mod"
  fi
  jar="$build_dir/tasks/_${mod}_$variant/$mod-jvm.jar"
  if [ ! -s "$jar" ] || [ ! -d "$module_dir/src" ]; then
    echo "kotlin-coverage-check: missing $mod production jar or sources: $jar, $module_dir/src" >&2
    exit 1
  fi
  classfiles_args+=(--classfiles "$jar")
  sourcefiles_args+=(--sourcefiles "$module_dir/src")
done

echo "kotlin-coverage-check: generating report from ${#toolchain_test_modules[@]} modules"
rm -rf "$html_report"
mkdir -p "$html_report"
java -jar "$cli_jar" report "$exec_file" \
  "${classfiles_args[@]}" \
  "${sourcefiles_args[@]}" \
  --xml "$xml_report" \
  --html "$html_report" \
  --name "Lomo quality coverage"

set +e
python3 quality/scripts/kotlin_coverage_report.py "$xml_report" "$coverage_min_bound"
coverage_status=$?
set -e

if [ "$test_status" -ne 0 ]; then
  echo "kotlin-coverage-check: tests failed with exit $test_status" >&2
  exit "$test_status"
fi
if [ ! -s "$html_report/index.html" ]; then
  echo "kotlin-coverage-check: missing or empty HTML report at $html_report/index.html" >&2
  exit 1
fi
if [ "$coverage_status" -ne 0 ]; then
  exit "$coverage_status"
fi

echo "kotlin-coverage-check: ok"
