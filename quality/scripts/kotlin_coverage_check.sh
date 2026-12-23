#!/usr/bin/env bash
# Coverage verification via JaCoCo runtime agent (minBound 70).
set -euo pipefail

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
read -r -a toolchain_test_modules <<< "${LOMO_KOTLIN_TEST_MODULE_ARGS:?xtask must provide LOMO_KOTLIN_TEST_MODULE_ARGS}"

JACOCO_VERSION="0.8.14"
JACOCO_AGENT_SHA256="3fb76eea65f81bd9415202bab34b6571728841dff1ab8e6bbe81adc2e299face"
JACOCO_CLI_SHA256="811c7f8c6b358c5d68a8973cfa867f6892be7a671b697a4b13c4b447e6daf75c"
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

rm -f "$exec_file"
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
python3 - "$xml_report" "$coverage_min_bound" <<'PY'
import fnmatch
import sys
import xml.etree.ElementTree as ET

xml_path, min_bound_s = sys.argv[1], sys.argv[2]
min_bound = float(min_bound_s)
root = ET.parse(xml_path).getroot()

# Excluded framework, UI-boilerplate, and platform-binding surfaces.
packages_excl = [
    "com.lomo.ui",
    "com.lomo.app.util",
    "com.lomo.app.presentation",
    "com.lomo.app.feature.settings",
    "com.lomo.data.source",
    "com.lomo.data.media",
    "com.lomo.data.security",
]
class_patterns = [
    "*.BuildConfig",
    "*.Manifest*",
    "*.R",
    "*.R$*",
    "*.ComposableSingletons*",
    "com.lomo.app.MainActivity*",
    "com.lomo.app.LomoApplication*",
    "com.lomo.app.LomoAppRootKt*",
    "com.lomo.app.navigation*",
    "com.lomo.app.repository.AppWidgetRepository*",
    "com.lomo.app.widget*",
    "com.lomo.app.di*",
    "com.lomo.app.theme*",
    "com.lomo.app.benchmark*",
    "com.lomo.app.media.AudioPlayerManager*",
    "com.lomo.app.feature.main.MemoUiImageContentResolver*",
    "com.lomo.app.provider.ImageMapProvider*",
    "com.lomo.app.feature.*.*Presenter*",
    "com.lomo.app.feature.*.*ScreenKt*",
    "com.lomo.app.feature.*.*SectionKt*",
    "com.lomo.app.feature.*.*SectionsKt*",
    "com.lomo.app.feature.*.*BannerKt*",
    "com.lomo.app.feature.*.*DialogsKt*",
    "com.lomo.app.feature.*.*DialogKt*",
    "com.lomo.app.feature.*.*DialogHostKt*",
    "com.lomo.app.feature.*.*LayoutKt*",
    "com.lomo.app.feature.*.*SheetKt*",
    "com.lomo.app.feature.*.*PanelKt*",
    "com.lomo.app.feature.*.*ScaffoldKt*",
    "com.lomo.app.feature.*.*ContentKt*",
    "com.lomo.app.feature.*.*TopBarKt*",
    "com.lomo.app.feature.*.*FabKt*",
    "com.lomo.app.feature.*.*StateHostsKt*",
    "com.lomo.app.feature.*.*NavigationActionsKt*",
    "com.lomo.app.feature.*.*EventEffectsKt*",
    "com.lomo.app.feature.*.*EmptyStateKt*",
    "com.lomo.app.feature.*.*SupportKt*",
    "com.lomo.app.feature.*.*SyncContainersKt*",
    "com.lomo.app.feature.*.*DialogOptionsKt*",
    "com.lomo.app.feature.*.*InteractionHostKt*",
    "com.lomo.app.feature.*.*BinderKt*",
    "com.lomo.app.feature.*.*EntryKt*",
    "com.lomo.app.feature.*.*CardListAnimationKt*",
    "com.lomo.app.feature.*.*ControllerKt*",
    "com.lomo.app.feature.*.*UiState*",
    "com.lomo.app.feature.*.*UiSnapshot*",
    "com.lomo.app.feature.*.*LocalState*",
    "com.lomo.app.feature.*.*HostState*",
    "com.lomo.app.feature.*.*Features*",
    "com.lomo.app.feature.*.*Actions*",
    "com.lomo.app.feature.*.*DialogState*",
    "com.lomo.app.feature.*.*PaneKt*",
    "com.lomo.app.feature.*.*PanesKt*",
    "com.lomo.app.feature.*.*OverlayKt*",
    "com.lomo.app.feature.*.*BarsKt*",
    "com.lomo.app.feature.*.*SystemBarsKt*",
    "com.lomo.app.feature.*.*InputFieldKt*",
    "com.lomo.app.feature.*.*TrailingIconsKt*",
    "com.lomo.app.feature.*.*EffectsKt*",
    "com.lomo.app.feature.*.*EffectHostKt*",
    "com.lomo.app.feature.*.*SheetHostKt*",
    "com.lomo.app.feature.*.*ShellKt*",
    "com.lomo.app.feature.*.*IndicatorKt*",
    "com.lomo.app.feature.*.*DiscoveryListKt*",
    "com.lomo.app.feature.*.*CommandHandlerKt*",
    "com.lomo.app.feature.*.*CommandsKt*",
    "com.lomo.app.feature.*.*PermissionGateKt*",
    "com.lomo.app.feature.*.*PermissionHandlersKt*",
    "com.lomo.app.feature.*.*PreheatKt*",
    "com.lomo.app.feature.main.MainMemoEditorSurfaceKt*",
    "com.lomo.app.feature.main.MainScreenBindings*",
    "com.lomo.app.feature.main.MainScreenFullyDrawnKt*",
    "com.lomo.app.feature.main.MainMemoFilterColorPolicyKt*",
    "com.lomo.app.feature.main.MemoListExpandCoordinatorKt*",
    "com.lomo.app.feature.memo.MemoAutoSaveNotifierKt*",
    "com.lomo.app.feature.quickball.QuickBallPresentationKt*",
    "com.lomo.app.feature.statistics.StatisticsShareKt*",
    "com.lomo.app.feature.preferences.PlatformFontFamilyLoader*",
    "com.lomo.app.AndroidExternalAppCommandStore*",
    "com.lomo.app.AndroidKeystoreHmacKeyEntry*",
    "com.lomo.app.startup.AndroidDynamicShortcutPublisher*",
    "com.lomo.data.di*",
    "com.lomo.data.engine.*PerfProbe*",
    "com.lomo.data.engine.SyncProbeMeasurement*",
    "com.lomo.data.engine.SyncBackendObservation*",
    "com.lomo.data.engine.lan.AndroidLanRuntimeNetworkMonitor*",
    "com.lomo.data.local.datastore.LomoDataStoreKeys*",
    "com.lomo.data.local.datastore.LomoDataStoreKt*",
    "com.lomo.data.recording.RecordingNotifier*",
    "com.lomo.data.recording.RecordingForegroundService*",
    "com.lomo.data.recording.RecordingActionReceiver*",
    "com.lomo.data.reminder.ReminderNotifier*",
    "com.lomo.data.reminder.ReminderAlarmReceiver*",
    "com.lomo.data.reminder.ReminderActionReceiver*",
    "com.lomo.data.reminder.ReminderBootReceiver*",
    "com.lomo.data.repository.PackageManagerAppUpdateApkVerifier*",
    "com.lomo.data.resources.ApkDataAndroidResources*",
    "com.lomo.data.share.NsdDiscoveryService*",
    "com.lomo.data.share.ShareServiceLifecycleController*",
    "com.lomo.data.share.ShareServiceManager*",
]


def pkg_excluded(pkg_slash: str) -> bool:
    dotted = pkg_slash.replace("/", ".")
    return any(dotted == p or dotted.startswith(p + ".") for p in packages_excl)


def class_excluded(class_slash: str) -> bool:
    dotted = class_slash.replace("/", ".")
    simple = dotted.rsplit(".", 1)[-1]
    for pat in class_patterns:
        if fnmatch.fnmatchcase(dotted, pat):
            return True
        if fnmatch.fnmatchcase(class_slash, pat.replace(".", "/")):
            return True
        if pat.startswith("*.") and fnmatch.fnmatchcase(simple, pat[2:]):
            return True
    return False


all_lines = root.find("counter[@type='LINE']")
if all_lines is None:
    raise SystemExit("kotlin-coverage-check: missing aggregate line counter")
all_covered = int(all_lines.attrib["covered"])
all_total = all_covered + int(all_lines.attrib["missed"])
if not all_total:
    raise SystemExit("kotlin-coverage-check: no executable lines")
print(f"kotlin-coverage-check: unfiltered line coverage {100 * all_covered / all_total:.2f}% "
      f"covered={all_covered} total={all_total}")

missed = 0.0
covered = 0.0
# Every class outside the explicit, reviewable exclusions above counts. An untested class is
# missed surface, never silently dropped from the denominator.
for pkg in root.findall("package"):
    pname = pkg.get("name", "")
    if pkg_excluded(pname):
        continue
    for cls in pkg.findall("class"):
        cname = cls.get("name", "")
        if class_excluded(cname):
            continue
        for counter in cls.findall("counter"):
            if counter.get("type") == "LINE":
                missed += float(counter.get("missed", "0"))
                covered += float(counter.get("covered", "0"))
                break

total = missed + covered
pct = 0.0 if total == 0 else (covered / total) * 100.0
print(
    f"kotlin-coverage-check: filtered line coverage {pct:.2f}% "
    f"covered={covered:.0f} missed={missed:.0f} (min {min_bound:.0f}%)"
)
if total == 0:
    print("kotlin-coverage-check: empty coverage totals after filters", file=sys.stderr)
    sys.exit(1)
if pct + 1e-9 < min_bound:
    print("kotlin-coverage-check: coverage below bound", file=sys.stderr)
    sys.exit(1)
PY
coverage_status=$?
set -e

if [ "$test_status" -ne 0 ]; then
  echo "kotlin-coverage-check: tests failed with exit $test_status" >&2
  exit "$test_status"
fi
if [ "$coverage_status" -ne 0 ]; then
  exit "$coverage_status"
fi

echo "kotlin-coverage-check: ok"
