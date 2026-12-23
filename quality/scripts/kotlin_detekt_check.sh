#!/usr/bin/env bash
# Architecture and style Detekt for product modules.
set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=quality/scripts/kotlin_detekt_env.sh
source "$script_dir/kotlin_detekt_env.sh"

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
build_dir="${LOMO_KOTLIN_BUILD_DIR:-${LOMO_GENERATED_ROOT:-$repo_root/target/lomo}/build/kotlin}"

report_root="${LOMO_REPORTS_DIR:-$repo_root/reports}/detekt"
mkdir -p "$report_root"

# The architecture/style gate must always load its own rule set. An ambient
# LOMO_DETEKT_INCLUDE_CUSTOM_RULES=0 must not silently strip every com.lomo.* rule
# from a gate run (formatting scripts may still opt out through the same variable).
export LOMO_DETEKT_INCLUDE_CUSTOM_RULES=1

# An *unset* LOMO_DETEKT_MODULES means the default product set; an explicitly set but
# empty/blank value is a caller error — an empty module list must never pass vacuously.
# Validate before the canary contracts so a bad invocation fails fast and loud.
if [ -z "${LOMO_DETEKT_MODULES+set}" ]; then
  modules_csv="app,domain,data,ui-components"
else
  modules_csv="$LOMO_DETEKT_MODULES"
fi
IFS=',' read -r -a modules <<< "$modules_csv"
if [ "${#modules[@]}" -eq 0 ]; then
  echo "kotlin-detekt-check: LOMO_DETEKT_MODULES resolved to zero modules — refusing a vacuous pass" >&2
  exit 1
fi

declare -A module_config=(
  [app]="quality/detekt/config/app.yml"
  [domain]="quality/detekt/config/domain.yml"
  [data]="quality/detekt/config/data.yml"
  [ui-components]="quality/detekt/config/ui-components.yml"
)

for module in "${modules[@]}"; do
  if [ -z "$module" ]; then
    echo "kotlin-detekt-check: empty module name in LOMO_DETEKT_MODULES" >&2
    exit 1
  fi
  if [ -z "${module_config[$module]+configured}" ]; then
    echo "kotlin-detekt-check: unknown module $module" >&2
    exit 1
  fi
done

mode="${LOMO_DETEKT_MODE:-light}"
case "$mode" in
  light) bash "$script_dir/test/detekt_activation_contract_test.sh" ;;
  full)
    mkdir -p "$report_root/symbols"
    stage="$(mktemp -d "$report_root/symbols/analysis.XXXXXX")"
    trap 'rm -r -- "$stage"' EXIT
    # Semantic canary: full mode must prove type-resolved rules actually fire
    # (NoInferredMutableFlowExposure / ForbiddenMethodCall appear in full but not
    # light). Without this, a "full" run whose type resolution silently degraded
    # would still report success.
    LOMO_DETEKT_CANARY_MODULES="$modules_csv" bash "$script_dir/test/detekt_full_analysis_contract_test.sh" "$report_root"
    ;;
  *) echo "kotlin-detekt-check: unknown analysis mode $mode" >&2; exit 1 ;;
esac

failed=0
for module in "${modules[@]}"; do
  input="apps/android/$module/src"
  if [ ! -d "$input" ]; then
    echo "kotlin-detekt-check: missing input directory $input" >&2
    failed=1
    continue
  fi
  config="${module_config[$module]}"
  baseline="apps/android/$module/detekt-baseline.xml"
  if [ -f "$baseline" ]; then
    echo "kotlin-detekt-check: baselines cannot exempt architecture violations: $baseline" >&2
    failed=1
    continue
  fi
  report="$report_root/${module}-${mode}.html"

  echo "kotlin-detekt-check: analyzing $module ($input)"
  args=(
    --input "$input"
    --config "$config"
    --build-upon-default-config
    --report "html:$report"
    --report "checkstyle:$report_root/${module}-${mode}.xml"
  )
  if [ "$mode" = full ]; then
    analysis_args="$report_root/${module}-analysis-args"
    # Analyze with the exact compiler arguments that passed the semantic fixture.
    mapfile -d '' -t compiler_args < "$analysis_args"
    args+=("${compiler_args[@]}")
    export LOMO_SYMBOL_FACTS_DIR="$stage/$module"
    mkdir "$LOMO_SYMBOL_FACTS_DIR"
    export LOMO_BINDINGS_SOURCE="$repo_root/apps/android/native-bindings/src/LomoNativeBridge.kt"
  else
    args+=(--analysis-mode light)
  fi
  if ! lomo_detekt_run "${args[@]}"; then
    echo "kotlin-detekt-check: $module failed" >&2
    failed=1
  elif [ "$mode" = full ]; then
    # One complete file per module. Other builds can prune scratch or read the
    # previous snapshot while this invocation is still resolving Kotlin calls.
    python3 - "$input" "$report_root/symbols/index-$module.json" <<'PY'
import json
import os
from pathlib import Path
import sys

source, target = map(Path, sys.argv[1:])
directory = Path(os.environ["LOMO_SYMBOL_FACTS_DIR"])
expected = set(source.resolve().rglob("*.kt"))
expected.add(Path(os.environ["LOMO_BINDINGS_SOURCE"]))
records = [json.loads(file.read_bytes()) for file in sorted(directory.glob("*.json"))]
observed = {Path(record["path"]) for record in records}
if observed != expected or len(records) != len(expected):
    raise SystemExit(f"{source}: incomplete or duplicate Kotlin analysis results: {expected ^ observed}")
temporary = directory / "snapshot"
temporary.write_text(json.dumps(records, separators=(",", ":")), encoding="utf-8")
temporary.replace(target)
PY
  fi
done

if [ "$failed" -ne 0 ]; then
  echo "kotlin-detekt-check: architecture/style detekt failed" >&2
  exit 1
fi

echo "kotlin-detekt-check: ok"
