#!/usr/bin/env bash
set -euo pipefail
# Contract test: full Detekt resolves cross-file and Android SDK types via each module's
# real compile model (type-dependent rules fire in full mode but not light mode).

repo_root="$(git rev-parse --show-toplevel)"
source "$repo_root/quality/scripts/kotlin_detekt_env.sh"
fixture_root="$(mktemp -d /tmp/lomo-detekt-full.XXXXXX)"
trap 'rm -rf -- "$fixture_root"' EXIT

build_dir="${LOMO_KOTLIN_BUILD_DIR:-${LOMO_GENERATED_ROOT:-$repo_root/target/lomo}/build/kotlin}"
args_dir="${1:-$fixture_root}"

# The canary proves the modules the caller is about to analyze; standalone it proves all of them.
IFS=',' read -r -a modules <<< "${LOMO_DETEKT_CANARY_MODULES:-domain,data,app,ui-components}"
if [ "${#modules[@]}" -eq 0 ]; then
  echo "detekt-full-analysis: no modules to prove" >&2
  exit 1
fi

run_detekt() {
  local output="$1"
  shift
  local status=0
  lomo_detekt_run "$@" --report "checkstyle:$output.xml" > "$output.log" 2>&1 || status=$?
  if [ "$status" -eq 0 ] || [ ! -s "$output.xml" ]; then
    cat "$output.log" >&2
    exit 1
  fi
}

for module in "${modules[@]}"; do
  package="com.lomo.${module//-/}.detektcanary"
  source_root="$fixture_root/$module/src"
  mkdir -p "$source_root"
  cat > "$source_root/Factory.kt" <<KOTLIN
package $package
import kotlinx.coroutines.flow.MutableStateFlow
internal object Factory { fun writer() = MutableStateFlow(0) }
class RoutedUseCase { fun search() = "found" }
class DormantUseCase
fun forward(dropped: (String) -> String, operation: (String) -> String): String {
    if (false) dropped("dead")
    return operation("value")
}
fun explicitly(body: () -> String) = body.invoke()
KOTLIN
  cat > "$source_root/Bad.kt" <<KOTLIN
package $package
class WriterHolder { val changes = Factory.writer() }
fun forbiddenCase(value: String): String = value.lowercase()
KOTLIN
  cat > "$source_root/Reachability.kt" <<KOTLIN
package $package
import $package.RoutedUseCase as Search
class ZombieViewModel
class LiveViewModel
class FirstChoice
class SecondChoice
class Registered
class WidgetHost
enum class Catalog(val factory: () -> Any) { Widget(::WidgetHost) }
class Once
fun used(input: String) = input
fun abandoned(input: String) = input
fun direct() = "called"
fun unused() = "unused"
fun register(factory: () -> Any) = factory()
fun live(flag: Boolean) {
    val DormantUseCase = { LiveViewModel() }
    DormantUseCase()
    val literal = "DormantUseCase()"
    val type = $package.DormantUseCase::class
    /* outer /* nested */ DormantUseCase() */
    Search().search()
    forward(operation = ::used, dropped = ::abandoned)
    explicitly(::direct)
    val ignored = ::unused
    if (false) ZombieViewModel() else LiveViewModel()
    if (!false) register(::Registered) else register(::ZombieViewModel)
    if (flag) FirstChoice() else SecondChoice()
    while (false) ZombieViewModel()
    do { Once() } while (false)
    when {
        false -> ZombieViewModel()
        true -> LiveViewModel()
        else -> ZombieViewModel()
    }
    val unused = false && ZombieViewModel() == null
    return
    ZombieViewModel()
}
KOTLIN
  cat > "$source_root/Good.kt" <<KOTLIN
package $package
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
class ReaderHolder {
    private val writer = Factory.writer()
    val changes: StateFlow<Int> = writer.asStateFlow()
}
KOTLIN
  android=false
  if [ "$module" != domain ]; then
    android=true
    cat > "$source_root/AndroidBad.kt" <<KOTLIN
package $package
fun androidForbidden(context: android.content.Context): String = context.packageName.lowercase()
sealed class SharedReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {}
}
abstract class IntermediateReceiver : SharedReceiver()
class AlarmReceiver : IntermediateReceiver()
KOTLIN
  fi
  if [ "$module" = app ] || [ "$module" = ui-components ]; then
    cat > "$source_root/UiBad.kt" <<KOTLIN
package $package
import androidx.compose.animation.core.spring as platformMotion
import androidx.compose.material3.TextButton as PlatformAction
import androidx.compose.runtime.Composable
@Composable fun unstyled() {
    PlatformAction(onClick = {}) {}
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = {}) {}
    platformMotion<Float>()
}
KOTLIN
    cat > "$source_root/UiGood.kt" <<KOTLIN
package $package
fun Button() = "androidx.compose.material3.TextButton()"
fun spring() = "ModalBottomSheet()"
fun localCalls() = Button() + spring()
KOTLIN
  fi
  config="$repo_root/quality/detekt/config/$module.yml"
  python3 "$repo_root/quality/scripts/kotlin_analysis_input.py" detekt-args "$module" > "$args_dir/$module-analysis-args"
  mapfile -d '' -t compiler_args < "$args_dir/$module-analysis-args"
  LOMO_SYMBOL_FACTS_DIR="$fixture_root/$module/facts" \
    run_detekt "$fixture_root/$module-full" --input "$source_root" --config "$config" \
    --build-upon-default-config "${compiler_args[@]}"
  if [ "$module" = domain ]; then
    run_detekt "$fixture_root/$module-light" --input "$source_root" --config "$config" \
      --build-upon-default-config --analysis-mode light
  fi
  python3 -E - "$fixture_root" "$module" "$android" "$build_dir" "$args_dir/$module-analysis-args" <<'PY'
from pathlib import Path
import json
import os
import sys
import xml.etree.ElementTree as ET
root, module, android = Path(sys.argv[1]), sys.argv[2], sys.argv[3] == "true"
variant = "jvm-main" if module == "domain" else "android-debug"
model = json.loads((Path(sys.argv[4]) / "analysis-input" / f"{module}-{variant}.json").read_text())
args = Path(sys.argv[5]).read_bytes().decode().strip("\0").split("\0")
pairs = set(zip(args, args[1:]))
classpath = set(args[args.index("--classpath") + 1].split(os.pathsep))
if module == "app":
    for entry in classpath:
        assert not any(f"/CompiledJvmArtifact/{name}" in entry for name in ("data", "native-bindings")), \
            f"runtime-only module on the app compile classpath: {entry}"
if module == "ui-components":
    assert model["generated_sources"], "missing generated UI resources"
if model["generated_sources"]:
    assert model["outputs"], f"{module}: missing compiled resources"
    for path in model["generated_sources"]:
        assert Path(path).exists() and ("--input", path) not in pairs, f"{module}: invalid generated input {path}"
    for output in model["outputs"]:
        assert output in classpath and f"-Xfriend-paths={output}" in args, f"{module}: inaccessible output {output}"

for argument in model["compiler_arguments"]:
    assert argument in args, f"{module}: missing compiler argument {argument}"
plugins = [Path(item.removeprefix("-Xplugin=")) for item in args if item.startswith("-Xplugin=")]
assert len(plugins) == len(model["compiler_plugins"]), f"{module}: unexpected compiler plugins"
for plugin in model["compiler_plugins"]:
    coords = plugin["coordinates"]
    jar = f"{coords['artifactId']}-{coords['version']}.jar"
    assert any(path.name == jar and path.is_file() for path in plugins), f"{module}: missing {jar}"
    for option in plugin["options"]:
        value = f"plugin:{plugin['id']}:{option['name']}={option['value']}"
        assert ("-P", value) in pairs, f"{module}: missing {value}"

facts = [json.loads(path.read_text()) for path in (root / module / 'facts').glob('*.json')]
graph, = [item for item in facts if Path(item['path']).name == 'Reachability.kt']
package = 'com.lomo.' + module.replace('-', '') + '.detektcanary.'
def targets(kind):
    return {to.removeprefix(package) for source, to in graph[kind] if source == package + 'live'}
calls, registrations = targets('edges'), targets('references')
invoked = {parameter for item in facts for parameter in item["invoked_parameters"]}
callbacks = {target.removeprefix(package) for item in facts
             for source, parameter, target in item["arguments"]
             if source == package + "live" and parameter in invoked}
assert {"used", "direct"} <= callbacks, f"{module}: lost invoked function arguments {callbacks}"
assert not {"unused", "abandoned"}.intersection(calls | callbacks), f"{module}: counted a dropped reference"
assert 'RoutedUseCase.search' in calls, f'{module}: lost aliased production call'
assert 'DormantUseCase' not in calls | registrations, f'{module}: a shadow, literal or type created a caller'
assert 'ZombieViewModel' not in calls | registrations, f'{module}: dead branch validated an FFI root'
assert {'LiveViewModel', 'FirstChoice', 'SecondChoice', 'Once'} <= calls, f'{module}: lost live calls {calls}'
assert any(target == package + "WidgetHost" for _, target in graph["references"]), "lost enum factory"
assert 'Registered' in registrations, f'{module}: lost a live factory reference'
assert 'Registered' not in calls, f'{module}: a factory reference is not a direct invocation'
def findings(mode, name):
    return {error.attrib['source'].rsplit('.', 1)[-1]
            for file in ET.parse(root / f'{module}-{mode}.xml').getroot().findall('file')
            if Path(file.attrib['name']).name == name for error in file.findall('error')}
required = {'NoInferredMutableFlowExposure', 'ForbiddenMethodCall'}
if (root / f'{module}-light.xml').exists():
    assert not required.intersection(findings('light', 'Bad.kt')), 'light falsely claims full semantic coverage'
missing = required - findings('full', 'Bad.kt')
assert not missing, f"{module}: full missing type diagnostics: {missing}"
assert 'NoInferredMutableFlowExposure' not in findings('full', 'Good.kt'), f"{module}: read-only alias rejected"
if module in {"app", "ui-components"}:
    violations = [error.attrib["message"] for file in ET.parse(root / f"{module}-full.xml").getroot().findall("file")
                  if Path(file.attrib["name"]).name == "UiBad.kt" for error in file.findall("error")
                  if error.attrib["source"].endswith(".ResolvedCallGraph")]
    for api in ("TextButton", "ModalBottomSheet", "spring"):
        assert any(api in message for message in violations), f"{module}: missed direct {api} call {violations}"
    assert "ResolvedCallGraph" not in findings("full", "UiGood.kt"), f"{module}: local lookalike was rejected"
if android:
    host, = [item for item in facts if Path(item['path']).name == 'AndroidBad.kt']
    assert set(host["roots"]) == {package + "AlarmReceiver"}, f"{module}: non-instantiable platform holder"
    for child, base in [("AlarmReceiver", "IntermediateReceiver"), ("IntermediateReceiver", "SharedReceiver")]:
        assert [package + child, package + base] in host["edges"], f"{module}: lost inherited dispatch"
    assert 'ForbiddenMethodCall' in findings('full', 'AndroidBad.kt'), \
        f"{module}: android.jar types do not resolve in full analysis"
print(f'detekt-full-analysis: semantic canary passed for {module}')
PY
done
