#!/usr/bin/env bash
set -euo pipefail

# Contract test: the real Detekt CLI, service loader, plugin jar, and production configs
# enforce native, mutable-flow, and suppression rules against negative/positive fixtures.

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
# shellcheck source=quality/scripts/kotlin_detekt_env.sh
source "$repo_root/quality/scripts/kotlin_detekt_env.sh"

scratch="$(mktemp -d /tmp/lomo-detekt-activation.XXXXXX)"
trap 'rm -rf -- "$scratch"' EXIT
# Parent directory names must not alter source classification or the module inventory.
fixture_root="$scratch/test/src/checkout"

failed=0
for module in app domain data ui-components; do
  case "$module" in
    ui-components) package="com.lomo.ui" ;;
    *) package="com.lomo.$module" ;;
  esac
  source_root="$fixture_root/$module/src/model"
  mkdir -p "$source_root" "$fixture_root/$module/suppression/src/model"
  printf 'package %s.model\n\nimport kotlinx.coroutines.flow.MutableStateFlow\nimport kotlinx.coroutines.flow.StateFlow\nimport kotlinx.coroutines.flow.asStateFlow\n/**\n * A legal read-only state owner.\n */\nclass RuleProbe {\n  private val source = MutableStateFlow(0)\n  val state: StateFlow<Int> = source.asStateFlow()\n}\n' \
    "$package" > "$source_root/RuleProbe.kt"
  printf 'package %s.model\n\nexternal fun unexpectedNativeBoundary()\n' "$package" > "$source_root/NativeProbe.kt"
  printf 'package %s.model\n\nimport kotlinx.coroutines.flow.MutableStateFlow\nclass StreamProbe { val writer = MutableStateFlow(0) }\n' \
    "$package" > "$source_root/StreamProbe.kt"
  printf '@file:Suppress("all")\n\npackage %s.model\n\ndata class SuppressedProbe(val value: String)\n' \
    "$package" > "$fixture_root/$module/suppression/src/model/SuppressedProbe.kt"

  mkdir -p "$fixture_root/$module/test/model"
  printf 'package %s.model\n\nfun fromTest() = testHelper(1) // unusedProbe(1)\n' "$package" > "$fixture_root/$module/test/model/HelperTest.kt"
  printf 'package %s.model\n\ninternal fun unusedProbe(i: Int) = i + 1\n' "$package" > "$source_root/Unused.kt"
  printf 'package %s.model\n\ninternal fun usedProbe(i: Int = 1) = i + 1\ninternal fun testHelper(i: Int) = i + 1\ninternal fun viaRef(i: Int) = i + 2\n' "$package" > "$source_root/Helper.kt"
  printf 'package %s.model\n\nfun consume(i: Int) = usedProbe() + i.let(::viaRef)\n' "$package" > "$source_root/Consumer.kt"

  for duplicate in First Second; do
    printf 'package %s.model\n\nfun duplicateProbe(i: Int) = i + 1\n' "$package" > "$source_root/$duplicate.kt"
  done

  config="$repo_root/quality/detekt/config/$module.yml"
  report="$fixture_root/$module.xml"
  # One JVM per configuration checks the good and bad controls together; inspect each file's
  # diagnostics so a forbidden fixture cannot conceal a false positive on the legal control.
  if lomo_detekt_run --input "$fixture_root/$module/src:$fixture_root/$module/suppression/src" --config "$config" --build-upon-default-config \
    --report "checkstyle:$report" > "$fixture_root/$module.log" 2>&1; then
    echo "detekt-activation: $module accepted forbidden source" >&2
    failed=1
  fi
  if ! python3 - "$report" "$module" <<'CHECK_REPORT'
import sys
from pathlib import Path
import xml.etree.ElementTree as ET

report, module = sys.argv[1:]
expected = {
    "NativeProbe.kt": {"NoHandwrittenNativeDeclaration"},
    "StreamProbe.kt": {"NoMutableFlowExposure"},
    "SuppressedProbe.kt": {"NoSourceSuppressions"},
    "First.kt": set(),
    "Second.kt": set(),
    "RuleProbe.kt": set(),
    "Unused.kt": {"NoUnreferencedTopLevelDeclaration"},
    "Helper.kt": set(),
    "Consumer.kt": set(),
}
observed = {name: set() for name in expected}
for file in ET.parse(report).getroot().findall("file"):
    name = Path(file.attrib["name"]).name
    if name not in observed:
        raise SystemExit(f"detekt-activation: {module} unexpected diagnostic input {name}")
    for error in file.findall("error"):
        observed[name].add(error.attrib["source"].rsplit(".", 1)[-1])
if "NoCrossFileDuplicateTopLevel" not in (observed.pop("First.kt") | observed.pop("Second.kt")):
    raise SystemExit(f"detekt-activation: {module} accepted duplicate helpers")
for name, required in expected.items():
    if name in {"First.kt", "Second.kt"}:
        continue
    missing = required - observed[name]
    if missing:
        raise SystemExit(f"detekt-activation: {module}/{name} missing findings: {sorted(missing)}")
    if not required and observed[name]:
        raise SystemExit(f"detekt-activation: {module} rejected {name}: {sorted(observed[name])}")
CHECK_REPORT
  then
    cat "$fixture_root/$module.log" >&2
    failed=1
  fi

done

if [ "$failed" -ne 0 ]; then
  exit 1
fi
echo "detekt-activation: all 4 production configurations rejected forbidden source and accepted legal source"
