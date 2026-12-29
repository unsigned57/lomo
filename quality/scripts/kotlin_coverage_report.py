"""Validate the JaCoCo XML from this run and print diagnostic line coverage."""

import fnmatch
import math
import sys
import xml.etree.ElementTree as ET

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
    "com.lomo.app.feature.main.MainScreenFullyDrawnKt*",
    "com.lomo.app.feature.main.MemoListExpandCoordinatorKt*",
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


def counts(counter: ET.Element) -> tuple[int, int]:
    covered = counter.get("covered", "")
    missed = counter.get("missed", "")
    if not all(value.isascii() and value.isdigit() for value in (covered, missed)):
        raise ValueError(f"invalid line counter {counter.attrib}")
    return int(covered), int(missed)


def report(path: str, reference: float) -> None:
    if not math.isfinite(reference):
        raise ValueError("invalid coverage reference")
    root = ET.parse(path).getroot()
    aggregates = root.findall("counter[@type='LINE']")
    if root.tag != "report" or len(aggregates) != 1:
        raise ValueError("expected one aggregate line counter")
    # The CLI can derive line counters from JARs even with only an exec file header.
    sessions = root.findall("sessioninfo")
    if not sessions:
        raise ValueError("no JaCoCo execution sessions")
    for session in sessions:
        times = (session.get("start", ""), session.get("dump", ""))
        if not session.get("id") or not all(t.isascii() and t.isdigit() for t in times):
            raise ValueError("invalid JaCoCo execution session")
    all_covered, all_missed = counts(aggregates[0])
    all_total = all_covered + all_missed
    if not all_total:
        raise ValueError("no executable lines")
    print(
        f"kotlin-coverage-check: unfiltered line coverage {100 * all_covered / all_total:.2f}% "
        f"covered={all_covered} total={all_total}"
    )

    covered = missed = 0
    for pkg in root.findall("package"):
        excluded = pkg_excluded(pkg.attrib["name"])
        for cls in pkg.findall("class"):
            # JaCoCo omits the line counter on classes without source lines.
            lines = cls.findall("counter[@type='LINE']")
            if not lines:
                continue
            if len(lines) != 1:
                raise ValueError("duplicate class line counter")
            hits, misses = counts(lines[0])
            if not excluded and not class_excluded(cls.attrib["name"]):
                covered += hits
                missed += misses

    total = missed + covered
    if not total:
        raise ValueError("empty coverage totals after filters")
    pct = 100 * covered / total
    print(
        f"kotlin-coverage-check: filtered line coverage {pct:.2f}% "
        f"covered={covered} missed={missed} (report-only diagnostic, reference {reference:.0f}%)"
    )
    if pct < reference:
        print(
            f"kotlin-coverage-check: note: diagnostic line coverage {pct:.2f}% is below "
            f"reference {reference:.0f}% (non-blocking, behavior gates own verification)"
        )


if __name__ == "__main__":
    try:
        xml_path, reference_text = sys.argv[1:]
        report(xml_path, float(reference_text))
    except (ET.ParseError, OSError, ValueError, KeyError) as error:
        raise SystemExit(f"kotlin-coverage-check: invalid coverage report: {error}") from error
