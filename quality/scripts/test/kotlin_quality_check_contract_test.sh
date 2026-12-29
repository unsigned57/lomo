#!/usr/bin/env bash
set -euo pipefail

# Contract test: lomo-xtask and Justfile own quality orchestration, Detekt rejects
# unverified plugin jars, and policy scripts keep outputs out of repository-root build/.

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
# shellcheck source=quality/scripts/kotlin_detekt_env.sh
source "$repo_root/quality/scripts/kotlin_detekt_env.sh"

fail() {
  echo "xtask-contract: $*" >&2
  exit 1
}

# Query the public recipe list. Private recipes and implementation layout may change.
if command -v just >/dev/null 2>&1; then
  recipes=" $(just --summary) "
  for command in commands bootstrap fmt dev bdd check bindings native build ci deps perf cache rust-toolchain-bump; do
    [[ "$recipes" == *" $command "* ]] || fail "missing command: $command"
  done
  for retired in install-tui test tui package-linux mutants check-linux usecase-reachability \
      device-smoke sync-provider-smoke; do
    [[ "$recipes" != *" $retired "* ]] || fail "retired command exposed: $retired"
  done
  just --dry-run _preflight origin >/dev/null 2>&1 || fail "pre-push command is unavailable"
fi
for generated in \
  apps/android/native-bindings/src/LomoNativeBridge.kt \
  apps/android/app/jniLibs/x86_64/liblomo_native.so \
  apps/android/app/.attach_pid1687684 \
  apps/android/quality/detekt-rules/.attach_pid42; do
  git check-ignore --no-index -q "$generated" || fail "generated path is not ignored: $generated"
done
if git check-ignore --no-index -q apps/android/app/src/.attach_pid42.kt; then
  fail "a Kotlin input resembling a JVM trigger must remain visible"
fi

for script in \
  quality/scripts/check_string_resource_parity.sh \
  quality/scripts/kotlin_detekt_env.sh \
  quality/scripts/kotlin_detekt_check.sh \
  quality/scripts/kotlin_test_style_check.sh \
  quality/scripts/kotlin_android_lint_check.sh \
  quality/scripts/kotlin_coverage_check.sh \
  quality/scripts/kotlin_detekt_format.sh \
  .githooks/pre-commit \
  .githooks/pre-push; do
  bash -n "$script"
done

# Exercise the public JaCoCo report command independently of the Android build and network.
(
  fixture="$(mktemp -d)"
  trap 'rm -rf -- "$fixture"' EXIT
  xml="$fixture/coverage.xml"
  write_coverage_sample() {
    printf '%s\n' '<report>' '<sessioninfo id="host" start="100" dump="150"/>' \
      '<package name="sample"><class name="sample/Invoice">' \
      "<counter type=\"LINE\" covered=\"$1\" missed=\"$2\"/>" \
      "</class></package><counter type=\"LINE\" covered=\"$1\" missed=\"$2\"/></report>" >"$xml"
  }
  write_coverage_sample 1 9
  output="$(python3 quality/scripts/kotlin_coverage_report.py "$xml" 70)" || fail "low coverage blocked"
  [[ "$output" == *'filtered line coverage 10.00% covered=1 missed=9'* ]] || fail "missing coverage diagnostic"
  write_coverage_sample 0 10
  python3 quality/scripts/kotlin_coverage_report.py "$xml" 70 >"$fixture/out" || fail "zero percent blocked"
  sed '/<sessioninfo /d' "$xml" >"$fixture/unmeasured.xml"
  if python3 quality/scripts/kotlin_coverage_report.py "$fixture/unmeasured.xml" 70 >"$fixture/out" 2>"$fixture/err"; then
    fail "accepted class counters without a JaCoCo execution session"
  fi
  sed 's/dump="150"/dump="NaN"/' "$xml" >"$fixture/bad-session.xml"
  if python3 quality/scripts/kotlin_coverage_report.py "$fixture/bad-session.xml" 70 >"$fixture/out" 2>"$fixture/err"; then
    fail "accepted invalid JaCoCo session metadata"
  fi
  for invalid in nan -5 3.5 ""; do
    write_coverage_sample "$invalid" 9
    if python3 quality/scripts/kotlin_coverage_report.py "$xml" 70 >"$fixture/out" 2>"$fixture/err"; then
      fail "accepted invalid coverage count '$invalid'"
    fi
  done
  write_coverage_sample 0 0
  if python3 quality/scripts/kotlin_coverage_report.py "$xml" 70 >"$fixture/out" 2>"$fixture/err"; then
    fail "accepted an empty coverage total"
  fi
)

# Exercise the wrapper through its command-line boundary without building the Android project.
(
  fixture="$(mktemp -d /tmp/lomo-host-engine.XXXXXX)"
  trap 'rm -rf -- "$fixture"' EXIT
  mkdir -p "$fixture/apps/android/app"
  cp kotlin "$fixture/kotlin"
  cp apps/android/app/module.yaml "$fixture/apps/android/app/"
  export LOMO_XTASK="$fixture/test-task"
  cat > "$LOMO_XTASK" <<'TASK'
#!/bin/sh
set -eu
[ "$*" = "bindings --jvm-test" ] || exit 91
printf '%s\n' '{"data":{"library":"/local engine/liblomo_test.so"}}'
TASK
  cat > "$fixture/apps/android/kotlin" <<'CLI'
#!/bin/sh
printf '%s\n' "$LOMO_TEST_ENGINE"
CLI
  chmod +x "$LOMO_XTASK" "$fixture/apps/android/kotlin"
  unset LOMO_TEST_ENGINE
  expect_engine() {
    local expected="$1" observed
    shift
    observed="$("$fixture/kotlin" "$@")" || fail "wrapper failed for $*"
    [[ "$observed" == "$expected" ]] || fail "unexpected test engine for $*"
  }
  for module in app domain ui-components; do
    expect_engine "" test --include-module="$module"
    expect_engine "" test -m "$module"
  done
  expect_engine "" test --help
  expect_engine "" test --exclude-module data
  expect_engine "" build --module data
  library='/local engine/liblomo_test.so'
  expect_engine "$library" test --include-module=data
  expect_engine "$library" test -m app --include-module data
  expect_engine "$library" test
)

# Simulate a failing semantic check. A comment mentioning the check must not satisfy the gate.
(
  fixture="$(mktemp -d /tmp/lomo-analysis-gate.XXXXXX)"
  trap 'rm -rf -- "$fixture"' EXIT
  mkdir -p "$fixture/test"
  cp quality/scripts/kotlin_detekt_check.sh quality/scripts/kotlin_detekt_env.sh "$fixture/"
  printf '[[ "$LOMO_DETEKT_CANARY_MODULES" == app ]] || exit 2\necho semantic-check-rejected >&2\nexit 1\n' > "$fixture/test/detekt_full_analysis_contract_test.sh"
  if LOMO_REPORTS_DIR="$fixture/out" LOMO_DETEKT_MODE=full LOMO_DETEKT_MODULES=app \
    bash "$fixture/kotlin_detekt_check.sh" >"$fixture/log" 2>&1; then
    fail "full analysis accepted a failed semantic check"
  fi
  grep -q 'semantic-check-rejected' "$fixture/log" || fail "full analysis did not run the semantic check"
)

# A failed or incomplete module analysis must leave the last complete snapshot readable.
(
  fixture="$(mktemp -d /tmp/lomo-symbols.XXXXXX)"
  trap 'rm -r -- "$fixture"' EXIT
  cp quality/scripts/kotlin_detekt_check.sh "$fixture/"
  cd "$fixture"
  git init -q
  mkdir -p test apps/android/{app,native-bindings}/src
  printf 'class Card\n' > apps/android/app/src/Card.kt
  printf 'class Bridge\n' > apps/android/native-bindings/src/LomoNativeBridge.kt
  printf ': > "$1/app-analysis-args"\n' > test/detekt_full_analysis_contract_test.sh
  cat > kotlin_detekt_env.sh <<'STUB'
lomo_detekt_run() {
  printf '{"path":"%s"}' "$LOMO_BINDINGS_SOURCE" > "$LOMO_SYMBOL_FACTS_DIR/generated.json"
  if [ "$OUTCOME" = error ]; then return 1; fi
  if [ "$OUTCOME" = complete ]; then
    printf '{"path":"%s/apps/android/app/src/Card.kt"}' "$PWD" > "$LOMO_SYMBOL_FACTS_DIR/source.json"
  fi
}
STUB
  export LOMO_REPORTS_DIR="$fixture/reports" LOMO_DETEKT_MODE=full LOMO_DETEKT_MODULES=app
  report="$LOMO_REPORTS_DIR/detekt/symbols/index-app.json"
  OUTCOME=complete bash kotlin_detekt_check.sh >log 2>&1 || fail "valid module analysis failed"
  cp "$report" accepted
  for outcome in error missing; do
    if OUTCOME="$outcome" bash kotlin_detekt_check.sh >log 2>&1; then
      fail "accepted $outcome module analysis"
    fi
    cmp -s accepted "$report" || fail "$outcome analysis displaced a complete report"
  done
)

# Concurrent readers on a fresh cache must both receive the complete pinned artifact.
(
  fixture="$(mktemp -d /tmp/lomo-parallel-plugin.XXXXXX)"
  trap 'rm -rf -- "$fixture"' EXIT
  plugin="$(lomo_detekt_coroutines_jar)"
  export LOMO_DETEKT_CACHE_DIR="$fixture/cache" GRADLE_USER_HOME="$fixture/gradle"
  mkfifo "$fixture/release"
  exec 7<>"$fixture/release"
  curl() {
    while [[ "$1" != -o ]]; do shift; done
    cp "$plugin" "$2"
    if mkdir "$fixture/first" 2>/dev/null; then
      read -r -t 4 -u 7 _ || :
    else
      printf 'done\n' >&7
    fi
  }
  lomo_detekt_coroutines_jar > "$fixture/one" &
  first=$!
  lomo_detekt_coroutines_jar > "$fixture/two" &
  second=$!
  status=0
  wait "$first" || status=1
  wait "$second" || status=1
  [[ "$status" == 0 ]] || fail "concurrent cold plugin resolution failed"
  for client in one two; do
    cmp "$plugin" "$(< "$fixture/$client")" || fail "partial plugin returned to $client"
  done
)

# Seed verified published plugins into the standard cache; no project Gradle cache is needed.
seed_format_fixture() {
  local dir="$1" real_wrapper real_coroutines real_cli_jar
  mkdir -p "$dir/cache/lomo/detekt" "$dir/home"
  real_wrapper="$(lomo_detekt_ktlint_jar)"
  cp "$real_wrapper" "$dir/cache/lomo/detekt/detekt-rules-ktlint-wrapper-${DETEKT_VERSION}.jar"
  real_coroutines="$(lomo_detekt_coroutines_jar)"
  cp "$real_coroutines" "$dir/cache/lomo/detekt/detekt-rules-coroutines-${DETEKT_VERSION}.jar"
  # The engine jar must carry the pinned digest — format resolves and verifies it
  # before any batch. Seed the real verified jar (resolved under the normal environment)
  # as a symlink; the run executes it for real, because the formatter's canary must be
  # reported by the actual ktlint rules (a stubbed JVM would make the contract vacuous).
  real_cli_jar="$(lomo_detekt_cli_jar)" || fail "cannot resolve the pinned detekt CLI jar"
  ln -s "$real_cli_jar" \
    "$dir/cache/lomo/detekt/detekt-cli-${DETEKT_VERSION}-all.jar"
  printf 'package contract\n\nclass Sample\n' > "$dir/Sample.kt"
}

run_format_against_fixture() {
  local dir="$1"
  HOME="$dir/home" \
    USER=lomo-format-contract-no-host \
    GRADLE_USER_HOME="$dir/gradle" \
    XDG_CACHE_HOME="$dir/cache" \
    LOMO_KOTLIN_BUILD_DIR="$dir/build" \
    LOMO_KOTLIN_WRAPPER=/bin/false \
    quality/scripts/kotlin_detekt_format.sh "${2:-files}" "$dir/Sample.kt"
}

(
  format_contract_dir="$(mktemp -d /tmp/lomo-format-contract.XXXXXX)"
  trap 'rm -rf -- "$format_contract_dir"' EXIT
  seed_format_fixture "$format_contract_dir"
  run_format_against_fixture "$format_contract_dir" >/dev/null || fail "format fixture"
  printf 'package contract\n\nfun  broken( ) =1\n' > "$format_contract_dir/Sample.kt"
  if run_format_against_fixture "$format_contract_dir" check >"$format_contract_dir/findings" 2>&1; then
    fail "scoped check accepted an unformatted file"
  fi
  grep -q 'Sample.kt.*FunKeywordSpacing' "$format_contract_dir/findings" || fail "wrong check failure"
  grep -Fq 'fun  broken( ) =1' "$format_contract_dir/Sample.kt" || fail "check rewrote the file"
  rm "$format_contract_dir/Sample.kt"
  if run_format_against_fixture "$format_contract_dir" check >"$format_contract_dir/missing" 2>&1; then
    fail "scoped check accepted a missing file"
  fi
) || fail "detekt formatting must accept a fat ktlint wrapper without ktlint-repackage"

(
  tamper_dir="$(mktemp -d /tmp/lomo-format-tamper.XXXXXX)"
  trap 'rm -rf -- "$tamper_dir"' EXIT
  seed_format_fixture "$tamper_dir"
  printf 'gate-state garbage, not a zip archive\n' > \
    "$tamper_dir/cache/lomo/detekt/detekt-rules-ktlint-wrapper-${DETEKT_VERSION}.jar"
  if run_format_against_fixture "$tamper_dir" >"$tamper_dir/out.log" 2>&1; then
    echo "xtask-contract: formatting accepted an unverifiable ktlint wrapper jar" >&2
    exit 1
  fi
  grep -q "not a readable zip" "$tamper_dir/out.log" || {
    echo "xtask-contract: tampered wrapper rejected for the wrong reason:" >&2
    cat "$tamper_dir/out.log" >&2
    exit 1
  }
) || fail "detekt formatting must reject a plugin jar that fails verification"

echo "xtask-contract: ok"
