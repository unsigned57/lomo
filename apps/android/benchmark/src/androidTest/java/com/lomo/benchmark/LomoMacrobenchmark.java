// AndroidX Macrobenchmark suite for installed Lomo debug/profileable release APKs.

package com.lomo.benchmark;

import android.app.UiAutomation;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Build;
import android.os.Trace;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.benchmark.ExperimentalConfig;
import androidx.benchmark.macro.BaselineProfileMode;
import androidx.benchmark.macro.CompilationMode;
import androidx.benchmark.macro.FrameTimingMetric;
import androidx.benchmark.macro.Metric;
import androidx.benchmark.macro.MacrobenchmarkScope;
import androidx.benchmark.macro.TraceSectionMetric;
import androidx.benchmark.macro.MemoryUsageMetric;
import androidx.benchmark.macro.StartupMode;
import androidx.benchmark.macro.StartupTimingMetric;
import androidx.benchmark.macro.junit4.BaselineProfileRule;
import androidx.benchmark.macro.junit4.MacrobenchmarkRule;
import androidx.benchmark.perfetto.PerfettoConfig;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.shell.Shell;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.Direction;
import androidx.test.uiautomator.StaleObjectException;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import kotlin.Unit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class LomoMacrobenchmark {

    // Package under measurement: the installed Amper-built Debug or profileable Release APK.
    static final String TARGET_PACKAGE = "com.lomo.app";
    static final String DOCUMENTS_UI = "com.android.documentsui";

    // Production anchors (apps/android/app/src/benchmark/BenchmarkAnchorContract.kt).
    private static final String MAIN_ROOT = "benchmark_main_root";
    private static final String MAIN_DRAWER_BUTTON = "benchmark_main_drawer_button";
    private static final String MAIN_SEARCH_BUTTON = "benchmark_main_search_button";
    private static final String MAIN_FILTER_BUTTON = "benchmark_main_filter_button";
    private static final String MAIN_CREATE_FAB = "benchmark_main_create_fab";
    private static final String SEARCH_ROOT = "benchmark_search_root";
    private static final String SEARCH_INPUT = "benchmark_search_input";
    private static final String SEARCH_CLEAR = "benchmark_search_clear";
    private static final String SEARCH_MODE_TOGGLE = "benchmark_search_mode_toggle";
    private static final String INPUT_SHEET_ROOT = "benchmark_input_sheet_root";
    private static final String INPUT_EDITOR = "benchmark_input_editor";
    private static final String INPUT_SUBMIT = "benchmark_input_submit";
    private static final String MEMO_MENU_ROOT = "benchmark_memo_menu_root";
    private static final String SETTINGS_ROOT = "benchmark_settings_root";
    private static final String SETTINGS_BACK_BUTTON = "benchmark_settings_back_button";
    private static final String TAG_ROOT = "benchmark_tag_root";
    private static final String TRASH_ROOT = "benchmark_trash_root";
    private static final String DRAWER_SETTINGS = "benchmark_drawer_settings";
    private static final String DRAWER_TRASH = "benchmark_drawer_trash";
    private static final String FILTER_SHEET_ROOT = "benchmark_filter_sheet_root";
    private static final String SORT_OPTION_CREATED_TIME = "benchmark_sort_option_created_time";
    private static final String SORT_OPTION_UPDATED_TIME = "benchmark_sort_option_updated_time";
    private static final String SORT_SELECTED_CREATED_TIME = "benchmark_sort_selected_created_time";
    private static final String SORT_SELECTED_UPDATED_TIME = "benchmark_sort_selected_updated_time";
    private static final String MEMO_ACTION_PIN = "benchmark_memo_action_pin";
    private static final String MEMO_ACTION_COPY = "benchmark_memo_action_copy";
    private static final String MEMO_ACTION_SHARE_MENU = "benchmark_memo_action_share_menu";
    private static final String MEMO_ACTION_SHARE = "benchmark_memo_action_share";
    private static final String MEMO_ACTION_LAN_SHARE = "benchmark_memo_action_lan_share";
    private static final String MEMO_ACTION_HISTORY = "benchmark_memo_action_history";
    private static final String MEMO_ACTION_EDIT = "benchmark_memo_action_edit";
    private static final String MEMO_ACTION_DELETE = "benchmark_memo_action_delete";
    private static final String TRASH_ACTION_RESTORE = "benchmark_trash_action_restore";
    private static final String TRASH_ACTION_DELETE_PERMANENTLY =
            "benchmark_trash_action_delete_permanently";
    private static final String VERSION_HISTORY_ROOT = "benchmark_version_history_root";

    // §3-C device CUJ anchors (BenchmarkAnchorContract.kt — same literals on both sides).
    private static final String DAILY_REVIEW_ROOT = "benchmark_daily_review_root";
    private static final String GALLERY_ROOT = "benchmark_gallery_root";
    private static final Pattern GALLERY_IMAGE_READY = Pattern.compile("benchmark_gallery_image_ready");
    private static final String MEMO_POSITION_PREFIX = "benchmark_memo_position_";
    private static final Pattern MEMO_POSITION_ID = Pattern.compile("^" + MEMO_POSITION_PREFIX + "[0-9]+$");
    private static final String STATISTICS_ROOT = "benchmark_statistics_root";
    private static final String DRAWER_DAILY_REVIEW = "benchmark_drawer_daily_review";
    private static final String DRAWER_GALLERY = "benchmark_drawer_gallery";
    private static final String DRAWER_STATISTICS = "benchmark_drawer_statistics";
    private static final String SETTINGS_SYNC_BACKUP = "benchmark_settings_sync_backup";
    private static final String SETTINGS_SYNC_CENTER = "benchmark_settings_sync_center";
    // Sync Center uses the same accessibility IDs as the navigation behavior scenarios.
    private static final String SYNC_CENTER_ROOT = "sync_center_root";
    private static final String SYNC_CONFLICT_ROOT = "benchmark_sync_conflict_root";
    private static final String SYNC_CENTER_TAB_CONFLICTS = "sync_center_tab_conflicts";
    private static final String GALLERY_REEL_ROOT = "benchmark_gallery_reel_root";
    private static final String LAN_SHARE_ROOT = "benchmark_lan_share_root";
    private static final String INPUT_EDITOR_EXPAND = "benchmark_input_editor_expand";

    private static final String GALLERY_CELL_PREFIX = "benchmark_gallery_cell_";
    private static final Pattern GALLERY_CELL_ID = Pattern.compile("^" + GALLERY_CELL_PREFIX + ".+$");
    private static final String FULLSCREEN_IMAGE = "Fullscreen image";

    private static final String INTENT_RESOLVER_PACKAGE = "com.android.intentresolver";
    // APPWIDGET_UPDATE is protected. A component ping exercises receiver dispatch only.
    static final String WIDGET_PING_ACTION = "com.lomo.app.action.BENCH_WIDGET_PING";
    private static final String WIDGET_RECEIVER = "com.lomo.app/.widget.LomoWidgetReceiver";
    private static final String MEMO_PINNED_BADGE = "benchmark_memo_pinned_badge";
    private static final String MEMO_MENU_PREFIX = "benchmark_memo_menu_";
    private static final String MEMO_CARD_PREFIX = "benchmark_memo_card_";
    private static final Pattern MEMO_CARD_ID = Pattern.compile("^" + MEMO_CARD_PREFIX + ".+$");
    private static final Pattern MAIN_CONTENT_ID =
            Pattern.compile("^(?:benchmark_main_empty|" + MEMO_CARD_PREFIX + ".+)$");
    private static final Pattern MEMO_MENU_BUTTON_ID =
            Pattern.compile("^" + MEMO_MENU_PREFIX + "(?!root$).+$");
    private static final String DRAWER_BENCH_TAG = "benchmark_drawer_tag_benchtag";
    private static final Pattern VERSION_HISTORY_CARD_ID =
            Pattern.compile("^benchmark_version_history_card_.+$");
    private static final Pattern VERSION_HISTORY_RESTORE_ID =
            Pattern.compile("^benchmark_version_history_restore_.+$");

    private static final int STARTUP_ITERATIONS = 5;
    private static final long WAIT_MS = TimeUnit.SECONDS.toMillis(15);
    private static final long SEED_DEADLINE_MS = TimeUnit.SECONDS.toMillis(60);
    /**
     * First-touch media hydration on a SAF workspace: the gallery query needs the seeded
     * memo's `has_attachment` projection plus `resolveMemoImages` — the first resolve probes
     * every media file through the SAF provider and is far slower than the steady-state
     * cell render the measure block is meant to capture. Setup blocks warm it once.
     */
    private static final long MEDIA_HYDRATE_WAIT_MS = TimeUnit.SECONDS.toMillis(90);
    // A fresh SAF reconcile over a pushed device corpus pays per-memo durable `.lomo`
    // record writes through the DocumentsProvider (~0.35 memos/s observed on
    // emulator-5554) — a 240-memo corpus needs ~12 minutes before the workspace root
    // commits, far longer than an interaction wait. Repeat grants reconcile read-bound
    // over the retained `.lomo` store and come up in a fraction of this bound.
    private static final long INDEX_WAIT_MS = TimeUnit.SECONDS.toMillis(1_200);
    // Fallback SAF workspace root used by `prepareWorkspace`/`startupDirty` when the runner
    // does not pass `workspaceRoot` — mirrors the xtask default corpus name.
    private static final String DEFAULT_WORKSPACE_NAME = "lomo-perf-device";
    private static final String DEFAULT_WORKSPACE_ROOT =
            "/sdcard/Documents/" + DEFAULT_WORKSPACE_NAME;
    // Expand/collapse needs the spatial animation plus the off-thread expanded-snapshot load
    // to settle before the collapse click targets the grown card bounds.
    private static final long INTERACTION_SETTLE_MS = 1_200;
    // Keystroke cadence for the search CUJ — continuous typing, not a paste: each key event
    // runs InputField recomposition and feeds the debounced query pipeline.
    private static final long TYPE_INTERVAL_MS = 80;
    // Two accessibility snapshots this far apart that report identical bounds for the same
    // node prove the row is settled — enter/exit/placement animations move bounds every frame.
    private static final long SETTLE_POLL_MS = 250;
    // A pushed→popped navigation transition keeps the destination's anchors out of the tree
    // for this long — below it a "not on main yet" probe cannot distinguish in-flight pop
    // from a stuck back stack.
    private static final long NAV_SETTLE_MS = 4_000;

    private static final Pattern EXPAND_AFFORDANCE_TEXT = Pattern.compile("^(Expand|展开)$");

    private static final String EXPAND_MEMO_MARKER = "benchmark-expand-probe";
    // Long enough that `shouldShowMemoCardExpand` (600-char threshold) exposes the expand
    // affordance; plain prose lines so clicks never hit links/todos/images.
    private static final String EXPAND_MEMO_BODY =
            EXPAND_MEMO_MARKER + "\n"
                    + "probe line 01 card expansion measurement padding padding padding\n"
                    + "probe line 02 card expansion measurement padding padding padding\n"
                    + "probe line 03 card expansion measurement padding padding padding\n"
                    + "probe line 04 card expansion measurement padding padding padding\n"
                    + "probe line 05 card expansion measurement padding padding padding\n"
                    + "probe line 06 card expansion measurement padding padding padding\n"
                    + "probe line 07 card expansion measurement padding padding padding\n"
                    + "probe line 08 card expansion measurement padding padding padding\n"
                    + "probe line 09 card expansion measurement padding padding padding\n"
                    + "probe line 10 card expansion measurement padding padding padding\n"
                    + "probe line 11 card expansion measurement padding padding padding\n"
                    + "probe line 12 card expansion measurement padding padding padding";

    @Rule
    public final MacrobenchmarkRule benchmarkRule = new MacrobenchmarkRule();

    @Rule
    public final BaselineProfileRule baselineProfileRule = new BaselineProfileRule();

    private static boolean applicationTraceChannel() {
        String channel = arg("measurementChannel", "redroid".equals(Build.HARDWARE)
                ? "application_trace" : "display_frames");
        if (!channel.equals("application_trace") && !channel.equals("display_frames")) {
            throw new IllegalArgumentException("Unknown measurement channel: " + channel);
        }
        return channel.equals("application_trace");
    }

    private static List<Metric> journeyMetrics() {
        List<Metric> metrics = new ArrayList<>();
        metrics.add(new TraceIntegrityMetric());
        if (applicationTraceChannel()) {
            metrics.add(new TraceSectionMetric("Choreographer#doFrame%", TraceSectionMetric.Mode.Sum.INSTANCE, "appDoFrame", true));
            metrics.add(new TraceSectionMetric("Choreographer#doFrame%", TraceSectionMetric.Mode.Max.INSTANCE, "appDoFrame", true));
            metrics.add(new TraceSectionMetric("DrawFrame%", TraceSectionMetric.Mode.Sum.INSTANCE, "appRenderThread", true));
        } else {
            metrics.add(new FrameTimingMetric());
        }
        metrics.add(new MemoryUsageMetric(MemoryUsageMetric.Mode.Last));
        String systemScenario = arg("systemScenario", null);
        if (systemScenario != null) metrics.add(new SystemSnapshotMetric(systemScenario));
        return metrics;
    }

    private enum LaunchSurface { MAIN, STARTUP_MAIN, ONBOARDING, CONFLICT }

    private static List<Metric> startupMetrics(StartupStateMetric.Content content) {
        if (!applicationTraceChannel()) {
            return List.of(new TraceIntegrityMetric(), new StartupTimingMetric(), new StartupStateMetric(content));
        }
        // Cold processes can start and finish before Perfetto's process-stats poll.
        // Optional memory/draw metrics would make AndroidX discard that whole iteration.
        // Startup requires the harness-owned semantic interval; CUJs own memory/draw costs.
        return List.of(new TraceIntegrityMetric(), new TraceSectionMetric(
                "lomoLaunchToReady", TraceSectionMetric.Mode.First.INSTANCE, "launchToReady", false));
    }

    private static List<Metric> onboardingMetrics() {
        List<Metric> metrics = new ArrayList<>(startupMetrics(StartupStateMetric.Content.ONBOARDING));
        if (!applicationTraceChannel()) metrics.add(new FrameTimingMetric());
        metrics.add(new TraceSectionMetric("lomoOnboarding", TraceSectionMetric.Mode.First.INSTANCE,
                "onboardingToMain", false));
        return metrics;
    }

    private static void launchTarget(MacrobenchmarkScope scope, StartupMode mode, LaunchSurface surface) {
        Intent intent = launchIntent();
        if (mode != StartupMode.HOT) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
        // AndroidX 1.5 sleeps two seconds on "current task has been brought to
        // the front". For HOT, wait for the platform command and active content
        // instead. StartupTimingMetric still reads the system's display timeline.
        if (!applicationTraceChannel() && mode != StartupMode.HOT) {
            scope.startActivityAndWait(intent);
            return;
        }
        Trace.beginSection("lomoLaunchToReady");
        try {
            String output = shellText("am start -W -n "
                    + Objects.requireNonNull(intent.getComponent()).flattenToString()
                    + " -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f "
                    + intent.getFlags());
            if (output.contains("Error:")) throw new IllegalStateException(output);
            // Unmeasured setup for WARM/HOT may need to create the task first.
            if (surface != LaunchSurface.MAIN && scope.getIteration() != null
                    && !Pattern.compile("(?m)^LaunchState: " + mode.name() + "$").matcher(output).find()) {
                throw new IllegalStateException("Expected " + mode + " launch: " + output);
            }
            if (surface == LaunchSurface.ONBOARDING) {
                Objects.requireNonNull(scope.getDevice().wait(
                        Until.findObject(By.text("Go to Settings")), WAIT_MS), "onboarding not ready");
            } else if (surface != LaunchSurface.CONFLICT) {
                awaitLaunchSurface(false);
            }
        } catch (IOException error) {
            throw new IllegalStateException("launch command failed", error);
        } finally {
            Trace.endSection();
        }
    }

    @Test
    public void startup() {
        measureMainStartup(StartupMode.COLD, false);
    }

    private void measureMainStartup(StartupMode mode, boolean dirty) {
        // A root can expose a skeleton before paging presents any memo.
        boolean requiresCard = arg("workspaceRoot", null) != null;
        List<Metric> metrics = new ArrayList<>(startupMetrics(
                requiresCard ? StartupStateMetric.Content.INDEXED : StartupStateMetric.Content.MAIN));
        if (requiresCard) {
            metrics.add(new TraceSectionMetric("lomoLaunchToFirstCard", TraceSectionMetric.Mode.First.INSTANCE,
                    "launchToFirstCard", false));
        }
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                metrics,
                compilationMode(),
                mode,
                dirty ? 3 : STARTUP_ITERATIONS,
                scope -> {
                    if (mode != StartupMode.COLD) return returnToLauncher(scope);
                    prepareColdProcess(scope);
                    if (dirty) makeWorkspaceDirty();
                    return Unit.INSTANCE;
                },
                scope -> {
                    if (mode == StartupMode.COLD) finishColdTraceSetup(scope);
                    Trace.beginSection(requiresCard ? "lomoLaunchToFirstCard" : "lomoLaunchToMainContent");
                    try {
                        launchTarget(scope, mode, LaunchSurface.STARTUP_MAIN);
                        awaitLaunchSurface(requiresCard);
                    } finally {
                        Trace.endSection();
                    }
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void frame() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiObject2 searchButton = scope.getDevice().wait(
                            Until.findObject(By.res(MAIN_SEARCH_BUTTON)), WAIT_MS);
                    Objects.requireNonNull(searchButton, "main search anchor missing");
                    searchButton.click();
                    UiObject2 searchRoot = scope.getDevice().wait(
                            Until.findObject(By.res(SEARCH_ROOT)), WAIT_MS);
                    Objects.requireNonNull(searchRoot, "search root anchor missing");
                    scope.getDevice().pressBack();
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void scroll() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    scrollMemoList(scope.getDevice());
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void create() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    createMemo(scope.getDevice(), "benchmark-cuj-probe");
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void expand() {
        String[] target = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, journeyMetrics(), compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    String marker = createMemo(device, EXPAND_MEMO_BODY);
                    target[0] = requireCard(device, marker).getResourceName();
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    String id = target[0];
                    BySelector collapsed = By.res(id).hasDescendant(By.text(EXPAND_AFFORDANCE_TEXT));
                    UiObject2 card = Objects.requireNonNull(device.wait(Until.findObject(collapsed), WAIT_MS),
                            "seeded long memo has no expand action");
                    int height = card.getVisibleBounds().height();
                    clickableAncestor(Objects.requireNonNull(card.findObject(By.text(EXPAND_AFFORDANCE_TEXT)),
                            "expand action disappeared")).click();
                    // The collapse chip moves below the viewport. This memo contains only plain text,
                    // so tapping its body can close it without activating a link or an attachment.
                    Pattern sameCard = Pattern.compile(Pattern.quote(id));
                    AnchorMatch expanded = device.wait(ignored -> {
                        AnchorMatch current = snapshotSettled(device, sameCard);
                        return current != null && current.bounds.height() > height && !device.hasObject(collapsed)
                                ? current : null;
                    }, WAIT_MS);
                    Objects.requireNonNull(expanded, "seeded memo did not expand");
                    BenchmarkWaits.requireSatisfied(device.click(expanded.bounds.centerX(), expanded.bounds.centerY()),
                            "collapse gesture failed");
                    BenchmarkWaits.requireSatisfied(device.wait(ignored -> {
                        AnchorMatch current = snapshotSettled(device, sameCard);
                        return current != null && current.bounds.height() == height && device.hasObject(collapsed);
                    }, WAIT_MS), "seeded memo did not return to its collapsed size");
                    return Unit.INSTANCE;
                });
    }

    /** Cold process per sample; startup is setup, first and repeat opens have separate slices. */
    @Test
    public void menu() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                sheetJourneyMetrics("lomoMenu"),
                compilationMode(),
                null,
                5,
                scope -> {
                    scope.killProcess();
                    launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN);
                    Objects.requireNonNull(scope.getDevice().wait(
                            Until.findObject(By.res(MEMO_CARD_ID)), INDEX_WAIT_MS),
                            "menu benchmark requires an indexed memo");
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    measuredSheetOpen(device, MEMO_MENU_BUTTON_ID, MEMO_MENU_ROOT, "lomoMenuFirstOpen");
                    dismissMeasuredSheet(device, MEMO_MENU_ROOT);
                    measuredSheetOpen(device, MEMO_MENU_BUTTON_ID, MEMO_MENU_ROOT, "lomoMenuRepeatOpen");
                    dismissMeasuredSheet(device, MEMO_MENU_ROOT);
                    return Unit.INSTANCE;
                });
    }

    private static List<Metric> sheetJourneyMetrics(String name) {
        List<Metric> metrics = new ArrayList<>(journeyMetrics());
        metrics.add(new TraceSectionMetric(name + "FirstOpen", TraceSectionMetric.Mode.First.INSTANCE,
                "firstOpen", false));
        metrics.add(new TraceSectionMetric(name + "RepeatOpen", TraceSectionMetric.Mode.First.INSTANCE,
                "repeatOpen", false));
        return metrics;
    }

    private static void measuredSheetOpen(UiDevice device, Pattern button, String root, String trace) {
        UiObject2 target = Objects.requireNonNull(device.wait(Until.findObject(By.res(button)), WAIT_MS),
                "sheet trigger missing: " + button);
        Trace.beginSection(trace);
        try {
            target.click();
            Objects.requireNonNull(device.wait(Until.findObject(By.res(root)), WAIT_MS),
                    "sheet root missing: " + root);
            device.waitForIdle();
        } finally {
            Trace.endSection();
        }
    }

    private static void dismissMeasuredSheet(UiDevice device, String root) {
        device.pressBack();
        BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(root)), WAIT_MS),
                "sheet did not dismiss: " + root);
        device.waitForIdle();
    }

    @Test
    public void search() {
        String[] query = new String[1];
        String[] marker = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, journeyMetrics(), compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    query[0] = alphabeticMarker();
                    marker[0] = createMemo(scope.getDevice(), query[0]);
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    enterSearchQuery(scope, query[0]);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(
                            By.res(SEARCH_ROOT).hasDescendant(committedCard(marker[0]))), WAIT_MS),
                            "no search result for the seeded query");
                    backToMain(device);
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    private static void enterSearchQuery(MacrobenchmarkScope scope, String text) {
        launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
        UiDevice device = scope.getDevice();
        clickWhenVisible(device, By.res(MAIN_SEARCH_BUTTON), "main search");
        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(By.res(SEARCH_ROOT)), WAIT_MS),
                "search results surface missing");
        // The field is a sibling of the results surface in the expanded search bar.
        clickWhenVisible(device, By.res(SEARCH_INPUT), "search field");
        typeIntoEditor(device, text);
        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(By.res(SEARCH_INPUT)
                .hasDescendant(By.clazz("android.widget.EditText").text(text))), WAIT_MS),
                "search field did not receive the complete query");
    }

    // ---- Device-perf plane scenarios (driven by `just perf device`; also runnable via
    // `just build android benchmark <name>` since every scenario is a real JUnit method). ----

    private static Unit returnToLauncher(MacrobenchmarkScope scope) {
        UiDevice device = scope.getDevice();
        String launcher = Objects.requireNonNull(device.getLauncherPackageName(), "No launcher");
        if (!device.pressHome() || !device.wait(Until.hasObject(By.pkg(launcher).depth(0)), WAIT_MS)) {
            throw new IllegalStateException("Home screen not visible before relaunch");
        }
        device.waitForIdle(WAIT_MS);
        return Unit.INSTANCE;
    }

    @Test
    public void startupWarm() {
        measureMainStartup(StartupMode.WARM, false);
    }

    @Test
    public void startupHot() {
        measureMainStartup(StartupMode.HOT, false);
    }

    /** Mutate the indexed workspace before each cold start, outside the launch interval. */
    @Test
    public void startupDirty() {
        measureMainStartup(StartupMode.COLD, true);
    }

    /**
     * A5 first-install onboarding: every iteration `pm clear`s the package (dropping the
     * persisted SAF tree grant and the app-private state) and removes the pushed corpus'
     * `.lomo` record store so the reconcile is write-bound like a true first mount. The
     * measured block then cold-launches into the onboarding CTA, drives the production
     * DocumentsUI grant flow (`grantPushedFolderInDocumentsUi`), and waits until the first
     * reconcile materializes a memo card. The application-trace channel reports launch
     * readiness and grant→reconcile→main readiness; display-capable devices additionally
     * use StartupTimingMetric/FrameTimingMetric. Requires a pushed SAF corpus: without
     * `workspaceName`/`workspaceRoot` the folder row never resolves and the scenario fails
     * closed inside the DocumentsUI drive.
     */
    @Test
    public void startupOnboarding() {
        measureFirstInstall(3, onboardingMetrics(), new ExperimentalConfig());
    }

    // This scenario needs semantic app markers and Binder waits, not the default
    // system-wide rendering/GC trace. Concurrent JNI/SAF work can overflow that stream
    // between file flushes, dropping the interval's start while the operation succeeds.
    private static final ExperimentalConfig WORKSPACE_TRACE_CONFIG = new ExperimentalConfig(
            new PerfettoConfig.Text("""
                    buffers { size_kb: 65536 fill_policy: RING_BUFFER }
                    data_sources {
                      config {
                        name: "linux.ftrace"
                        ftrace_config {
                          ftrace_events: "ftrace/print"
                          ftrace_events: "task/task_newtask"
                          ftrace_events: "task/task_rename"
                          atrace_categories: "binder_driver"
                          atrace_apps: "com.lomo.app"
                          atrace_apps: "com.lomo.benchmark.test"
                        }
                      }
                    }
                    data_sources {
                      config {
                        name: "linux.process_stats"
                        process_stats_config { scan_all_processes_on_start: true }
                      }
                    }
                    write_into_file: true
                    file_write_period_ms: 1000
                    flush_period_ms: 1000
                    """), null);

    /** Every iteration has a fresh app control store and a fresh corpus record store. */
    @Test
    public void workspaceFirstIndex() {
        measureFirstInstall(STARTUP_ITERATIONS, List.of(new TraceIntegrityMetric(),
                new TraceSectionMetric("lomoWorkspaceActivation", TraceSectionMetric.Mode.First.INSTANCE,
                        "workspaceFirstIndex", false)), WORKSPACE_TRACE_CONFIG);
    }

    @Test
    public void workspaceReopen() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                List.of(new TraceIntegrityMetric(), new TraceSectionMetric("lomoWorkspaceReopen",
                        TraceSectionMetric.Mode.First.INSTANCE, "workspaceReopen", false)),
                compilationMode(), StartupMode.COLD, STARTUP_ITERATIONS,
                LomoMacrobenchmark::prepareColdProcess,
                scope -> {
                    finishColdTraceSetup(scope);
                    Trace.beginSection("lomoWorkspaceReopen");
                    try {
                        launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN);
                        awaitLaunchSurface(true);
                    } finally {
                        Trace.endSection();
                    }
                    return Unit.INSTANCE;
                });
    }

    private void measureFirstInstall(
            int iterations, List<Metric> metrics, ExperimentalConfig traceConfig) {
        final String workspaceName =
                arg("workspaceName", DEFAULT_WORKSPACE_NAME);
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                metrics,
                iterations,
                traceConfig,
                compilationMode(),
                StartupMode.COLD,
                LomoMacrobenchmark::prepareColdProcess,
                scope -> {
                    finishColdTraceSetup(scope);
                    // Do this after AndroidX's shader/profile broadcasts. Starting a
                    // receiver on cleared data can schedule work before the COLD check
                    // and repopulate the app-private stores before the first launch.
                    resetToFirstInstall();
                    launchTarget(scope, StartupMode.COLD, LaunchSurface.ONBOARDING);
                    UiDevice device = scope.getDevice();
                    Trace.beginSection("lomoOnboarding");
                    try {
                        driveWorkspaceGrant(device, workspaceName);
                    } catch (IOException error) {
                        throw new IllegalStateException(
                                "SAF grant drive failed during onboarding measure", error);
                    } finally {
                        Trace.endSection();
                    }
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void drawer() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    UiObject2 drawerButton = device.wait(
                            Until.findObject(By.res(MAIN_DRAWER_BUTTON)), WAIT_MS);
                    Objects.requireNonNull(drawerButton, "drawer button anchor missing");
                    drawerButton.click();
                    UiObject2 drawer = device.wait(
                            Until.findObject(By.res(DRAWER_SETTINGS)), WAIT_MS);
                    Objects.requireNonNull(drawer, "drawer never rendered (settings entry missing)");
                    device.pressBack();
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void filterSort() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                sheetJourneyMetrics("lomoFilter"),
                compilationMode(),
                null,
                5,
                scope -> {
                    scope.killProcess();
                    launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN);
                    waitMain(scope.getDevice());
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    measuredSheetOpen(device, Pattern.compile(MAIN_FILTER_BUTTON), FILTER_SHEET_ROOT,
                            "lomoFilterFirstOpen");
                    dismissMeasuredSheet(device, FILTER_SHEET_ROOT);
                    measuredSheetOpen(device, Pattern.compile(MAIN_FILTER_BUTTON), FILTER_SHEET_ROOT,
                            "lomoFilterRepeatOpen");
                    UiObject2 sheet = device.wait(
                            Until.findObject(By.res(FILTER_SHEET_ROOT)), WAIT_MS);
                    Objects.requireNonNull(sheet, "filter sheet root anchor missing");
                    // The selected sort option carries the *_selected_* anchor, so tapping
                    // whichever unselected option exists deterministically toggles the sort.
                    UiObject2 option = device.findObject(By.res(SORT_OPTION_UPDATED_TIME));
                    String expectedSelected = SORT_SELECTED_UPDATED_TIME;
                    if (option == null) {
                        option = device.findObject(By.res(SORT_OPTION_CREATED_TIME));
                        expectedSelected = SORT_SELECTED_CREATED_TIME;
                    }
                    Objects.requireNonNull(
                            option, "filter sheet exposes no unselected sort option anchor");
                    clickableAncestor(option).click();
                    UiObject2 selected = device.wait(
                            Until.findObject(By.res(expectedSelected)), WAIT_MS);
                    Objects.requireNonNull(
                            selected, "sort selection never updated to " + expectedSelected);
                    device.pressBack();
                    return Unit.INSTANCE;
                });
    }

    /**
     * Scroll-to-top uses the default upward quick-ball gesture. A first-card witness must
     * disappear after scrolling and reappear after the gesture; an empty/short list fails closed.
     */
    @Test
    public void scrollTop() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    returnToListStart(device);
                    UiObject2 firstCard = Objects.requireNonNull(
                            device.wait(Until.findObject(By.res(MEMO_CARD_ID)), WAIT_MS),
                            "scroll-top needs a populated workspace");
                    String firstCardId = firstCard.getResourceName();
                    UiObject2 scrollable = feedList(device);
                    setFeedGestureMargins(device, scrollable);
                    scrollable.fling(Direction.DOWN);
                    scrollable.fling(Direction.DOWN);
                    BenchmarkWaits.requireSatisfied(
                            device.wait(Until.gone(By.res(firstCardId)), WAIT_MS),
                            "the memo list did not scroll far enough to hide the first card");
                    returnToListStart(device);
                    Objects.requireNonNull(
                            device.wait(Until.findObject(By.res(firstCardId)), WAIT_MS),
                            "upward quick-ball gesture did not return to the first card");
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void tag() {
        String[] marker = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, journeyMetrics(), compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    marker[0] = createMemo(scope.getDevice(), "benchmark tag probe #benchtag");
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openDrawerTo(device, DRAWER_BENCH_TAG);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(
                            By.res(TAG_ROOT).hasDescendant(committedCard(marker[0]))), WAIT_MS),
                            "the seeded memo was missing from its tag page");
                    device.pressBack();
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    /** Restore one seeded memo and remove the other, even if unrelated trash is present. */
    @Test
    public void trash() {
        String[] markers = new String[2];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    markers[0] = createMemo(device, "trash removal");
                    removeCard(device, markers[0], MEMO_ACTION_DELETE);
                    markers[1] = createMemo(device, "trash restore");
                    removeCard(device, markers[1], MEMO_ACTION_DELETE);
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openDrawerTo(device, DRAWER_TRASH);
                    awaitVisibleSurface(TRASH_ROOT, MEMO_CARD_ID, WAIT_MS);
                    removeCard(device, markers[1], TRASH_ACTION_RESTORE);
                    removeCard(device, markers[0], TRASH_ACTION_DELETE_PERMANENTLY);
                    device.pressBack();
                    waitMain(device);
                    requireCard(device, markers[1]);
                    return Unit.INSTANCE;
                });
    }

    private static void removeCard(UiDevice device, String marker, String action) {
        memoAction(device, marker, action);
        BenchmarkWaits.requireSatisfied(device.wait(Until.gone(committedCard(marker)), WAIT_MS),
                "memo stayed visible after " + action);
    }

    /** Restore an earlier body on the same memo and observe its committed revision. */
    @Test
    public void versionHistory() {
        String[] marker = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    marker[0] = createMemo(device, "original revision");
                    editMemo(device, marker[0], "original revision", "edited revision", false);
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    requireRevision(device, marker[0], "edited revision");
                    memoAction(device, marker[0], MEMO_ACTION_HISTORY);
                    awaitVisibleSurface(VERSION_HISTORY_ROOT, VERSION_HISTORY_CARD_ID, WAIT_MS);
                    tapFresh(device, VERSION_HISTORY_RESTORE_ID, "restore the previous revision");
                    BenchmarkWaits.requireSatisfied(
                            device.wait(Until.gone(By.res(VERSION_HISTORY_ROOT)), WAIT_MS),
                            "version history sheet stayed open after restore");
                    requireRevision(device, marker[0], "original revision");
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void settings() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openDrawerTo(device, DRAWER_SETTINGS);
                    UiObject2 settingsRoot = device.wait(
                            Until.findObject(By.res(SETTINGS_ROOT)), WAIT_MS);
                    Objects.requireNonNull(settingsRoot, "settings root anchor missing");
                    UiObject2 back = device.wait(
                            Until.findObject(By.res(SETTINGS_BACK_BUTTON)), WAIT_MS);
                    Objects.requireNonNull(back, "settings back anchor missing");
                    back.click();
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void searchClear() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, journeyMetrics(), compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    UiDevice device = scope.getDevice();
                    enterSearchQuery(scope, "clear probe");
                    clickWhenVisible(device, By.res(SEARCH_CLEAR), "clear search");
                    BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(SEARCH_CLEAR)), WAIT_MS),
                            "search clear action stayed visible");
                    UiObject2 editor = Objects.requireNonNull(device.findObject(
                            By.clazz("android.widget.EditText").hasAncestor(By.res(SEARCH_INPUT))),
                            "search field disappeared after clear");
                    if (!android.text.TextUtils.isEmpty(editor.getText())) {
                        throw new IllegalStateException("search field was not cleared");
                    }
                    backToMain(device);
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    /** Check the new card's pin badge in both states. Copy only measures menu dispatch. */
    @Test
    public void memoActions() {
        String[] marker = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    marker[0] = createMemo(scope.getDevice(), "menu actions");
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    BySelector pinned = committedCard(marker[0]).hasDescendant(By.res(MEMO_PINNED_BADGE));
                    memoAction(device, marker[0], MEMO_ACTION_PIN);
                    returnToListStart(device);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(pinned), WAIT_MS),
                            "target memo was not pinned");
                    memoAction(device, marker[0], MEMO_ACTION_PIN);
                    returnToListStart(device);
                    BySelector header = committedCard(marker[0]).hasDescendant(By.res(MEMO_MENU_BUTTON_ID));
                    BenchmarkWaits.requireSatisfied(device.wait(ignored ->
                            device.hasObject(header) && !device.hasObject(pinned), WAIT_MS),
                            "expected a visible unpinned memo header");
                    // The system clipboard overlay can cover a following menu.
                    memoAction(device, marker[0], MEMO_ACTION_COPY);
                    return Unit.INSTANCE;
                });
    }

    /** Full editor: verify the edited draft on disk before submitting the change. */
    @Test
    public void editorOpen() {
        String[] marker = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    marker[0] = createMemo(scope.getDevice(), "editor before");
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    editMemo(scope.getDevice(), marker[0], "editor before", "editor after", true);
                    return Unit.INSTANCE;
                });
    }

    private static void editMemo(
            UiDevice device, String marker, String before, String after, boolean expand) {
        String draftSlot = runAsTarget("p=files/datastore/lomo_prefs.preferences_pb; test -f $p; "
                + "if grep -aFq memo_edit_draft $p; then echo occupied; else test $? -eq 1; echo empty; fi");
        if (!draftSlot.trim().equals("empty")) {
            throw new IllegalStateException("Refusing to overwrite an existing edit draft");
        }
        memoAction(device, marker, MEMO_ACTION_EDIT);
        Objects.requireNonNull(device.wait(Until.findObject(By.res(INPUT_SHEET_ROOT)), WAIT_MS),
                "edit sheet did not open");
        if (expand) {
            // Both forms keep this toggle. Its accessible action changes with the form.
            BySelector compact = By.res(INPUT_EDITOR_EXPAND)
                    .hasDescendant(By.desc(Pattern.compile("Expand|展开")));
            BySelector expanded = By.res(INPUT_EDITOR_EXPAND)
                    .hasDescendant(By.desc(Pattern.compile("Collapse|折叠")));
            clickWhenVisible(device, compact, "expand editor");
            BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(expanded), WAIT_MS),
                    "editor did not expose the collapse action");
        }
        UiObject2 editor = Objects.requireNonNull(
                device.wait(Until.findObject(By.res(INPUT_EDITOR)), WAIT_MS), "edit field missing");
        if (!(marker + "\n" + before).equals(editor.getText())) {
            throw new IllegalStateException("the selected memo does not match the seeded text");
        }
        String changed = marker + "\n" + after;
        editor.setText(changed);
        awaitDraft(changed);
        tapFresh(device, Pattern.compile(INPUT_SUBMIT), "submit edited memo");
        BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(INPUT_SHEET_ROOT)), WAIT_MS),
                "edit sheet stayed open after submit");
        requireRevision(device, marker, after);
    }

    private static void requireRevision(UiDevice device, String marker, String body) {
        BySelector revision = committedCard(marker).hasDescendant(By.textContains(body));
        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(revision), SEED_DEADLINE_MS),
                "missing confirmed revision on " + marker);
    }

    /** Check the centered card because both neighbors can be partly on screen. */
    @Test
    public void reviewOpen() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openDrawerTo(device, DRAWER_DAILY_REVIEW);
                    AnchorMatch first = reviewCard(device, id -> true);
                    swipeReviewCard(device, first.bounds, true);
                    AnchorMatch next = reviewCard(device, id -> !first.id.equals(id));
                    swipeReviewCard(device, next.bounds, false);
                    reviewCard(device, first.id::equals);
                    device.pressBack();
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    private static AnchorMatch reviewCard(UiDevice device, Predicate<String> expected) {
        BySelector cards = By.res(MEMO_CARD_ID).hasAncestor(By.res(DAILY_REVIEW_ROOT));
        return Objects.requireNonNull(device.wait(ignored -> {
            int width = device.getDisplayWidth();
            try {
                for (UiObject2 card : device.findObjects(cards)) {
                    Rect bounds = card.getVisibleBounds();
                    if (!bounds.isEmpty() && Math.abs(bounds.centerX() - width / 2) < width / 16
                            && expected.test(card.getResourceName())) {
                        return new AnchorMatch(card.getResourceName(), bounds);
                    }
                }
            } catch (StaleObjectException changed) {
                // A page transition can replace a card while its bounds are being read.
                return null;
            }
            return null;
        }, WAIT_MS), "the expected daily review card did not reach the center");
    }

    private static void swipeReviewCard(UiDevice device, Rect card, boolean forward) {
        // The middle of a photo group belongs to its own horizontal pager.
        int header = card.top + Math.min(device.getDisplayWidth() / 12, card.height() / 5);
        swipeHorizontal(card, header, forward);
    }

    /** Statistics page: drawer entry → root wait → vertical scroll pass. */
    @Test
    public void statsOpen() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openDrawerTo(device, DRAWER_STATISTICS);
                    BySelector overview = By.text("Overview").hasAncestor(By.res(STATISTICS_ROOT));
                    // The heat map is independently scrollable. Only the page contains Overview.
                    UiObject2 root = Objects.requireNonNull(device.wait(Until.findObject(
                            By.res(STATISTICS_ROOT).hasDescendant(By.text("Overview"))), WAIT_MS),
                            "statistics content missing");
                    UiObject2 scroller = Objects.requireNonNull(
                            root.findObject(By.scrollable(true).hasDescendant(By.text("Overview"))),
                            "statistics page is not scrollable");
                    scroller.setGestureMarginPercentage(0.1f);
                    scroller.scroll(Direction.DOWN, 0.6f);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.gone(overview), WAIT_MS),
                            "statistics did not move beyond the overview");
                    scroller.scroll(Direction.UP, 0.6f);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(overview), WAIT_MS),
                            "statistics did not return to the overview");
                    device.pressBack();
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    /**
     * Gallery grid scroll — requires indexed media (`--corpus device`): without a
     * `benchmark_gallery_cell_*` node the scenario fails closed rather than measuring the
     * empty-gallery state.
     */
    @Test
    public void galleryScroll() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openGalleryWithImages(device);
                    device.pressBack();
                    waitMain(device);
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openGalleryWithImages(device);
                    scrollGallery(device, Direction.DOWN, 0.7f);
                    scrollGallery(device, Direction.UP, 0.7f);
                    device.pressBack();
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    private static String photo(int index) {
        String path = Objects.requireNonNull(arg("deviceImage" + index, null),
                "use a device corpus with the generated image paths");
        return "![shot " + index + "](" + path + ")";
    }

    private static String twoPhotos() {
        return photo(0) + "\n" + photo(1);
    }

    private static BySelector reelEntry(String marker) {
        return By.res(GALLERY_REEL_ROOT)
                .hasDescendant(By.textContains(marker))
                .hasDescendant(By.desc(FULLSCREEN_IMAGE));
    }

    /** From the selected cell move to the next memo, then to its second image. */
    @Test
    public void reelOpen() {
        String[] markers = new String[2];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    // Newest first. The layout can place the first memo below another tile.
                    markers[1] = createMemo(device, twoPhotos());
                    markers[0] = createMemo(device, photo(2));
                    openGalleryWithImages(device);
                    device.pressBack();
                    waitMain(device);
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    String cell = GALLERY_CELL_PREFIX + cardToken(device, markers[0]);
                    openDrawerTo(device, DRAWER_GALLERY);
                    awaitVisibleSurface(cell, GALLERY_IMAGE_READY, MEDIA_HYDRATE_WAIT_MS);
                    tapFresh(device, Pattern.compile(Pattern.quote(cell)), "reel launch image");
                    UiObject2 reel = Objects.requireNonNull(
                            device.wait(Until.findObject(reelEntry(markers[0])), WAIT_MS),
                            "the selected memo did not open");
                    swipeVertical(reel, true);
                    UiObject2 next = Objects.requireNonNull(device.wait(Until.findObject(
                            reelEntry(markers[1]).hasDescendant(By.text("1 / 2"))), WAIT_MS),
                            "the vertical swipe did not reveal the next memo");
                    Rect viewer = next.getVisibleBounds();
                    swipeHorizontal(viewer, viewer.centerY(), true);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(
                            reelEntry(markers[1]).hasDescendant(By.text("2 / 2"))), WAIT_MS),
                            "the horizontal swipe did not reveal the second image");
                    device.pressBack();
                    awaitVisibleSurface(GALLERY_ROOT, GALLERY_IMAGE_READY, WAIT_MS);
                    return Unit.INSTANCE;
                });
    }

    /** The single-memo viewer locks its horizontal pager while the photo is zoomed. */
    @Test
    public void imageViewerOpen() {
        String[] marker = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    marker[0] = createMemo(device, twoPhotos());
                    firstPhotoOnCard(device, marker[0], MEDIA_HYDRATE_WAIT_MS);
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    firstPhotoOnCard(device, marker[0], WAIT_MS).click();
                    UiObject2 image = viewerPhoto(device, marker[0], true);
                    image.pinchOpen(0.30f);
                    viewerPhoto(device, marker[0], false).pinchClose(0.90f);
                    viewerPhoto(device, marker[0], true);
                    device.pressBack();
                    awaitLaunchSurface(true);
                    return Unit.INSTANCE;
                });
    }

    private static UiObject2 firstPhotoOnCard(UiDevice device, String marker, long timeout) {
        UiObject2 card = Objects.requireNonNull(device.wait(Until.findObject(
                committedCard(marker).hasDescendant(By.desc("shot 0"))), timeout), "seeded image never decoded");
        return Objects.requireNonNull(card.findObject(By.desc("shot 0")), "first photo missing");
    }

    private static UiObject2 viewerPhoto(UiDevice device, String marker, boolean pagingEnabled) {
        BySelector first = reelEntry(marker).hasDescendant(By.text("1 / 2"));
        BySelector pager = By.scrollable(true).hasDescendant(By.desc(FULLSCREEN_IMAGE));
        BenchmarkWaits.requireSatisfied(device.wait(ignored ->
                        device.hasObject(first) && device.hasObject(pager) == pagingEnabled, WAIT_MS),
                "expected the first image with paging enabled=" + pagingEnabled);
        UiObject2 photo = Objects.requireNonNull(device.findObject(By.desc(FULLSCREEN_IMAGE)),
                "fullscreen image lost");
        photo.setGestureMarginPercentage(0.2f);
        return photo;
    }

    private static void openSyncCenter(UiDevice device) {
        openDrawerTo(device, DRAWER_SETTINGS);
        Objects.requireNonNull(device.wait(Until.findObject(By.res(SETTINGS_ROOT)), WAIT_MS),
                "settings root anchor missing");
        scrollUntilAnchorVisible(device, SETTINGS_SYNC_BACKUP);
        clickWhenVisible(device, By.res(SETTINGS_SYNC_BACKUP), "settings sync-backup row");
        scrollUntilAnchorVisible(device, SETTINGS_SYNC_CENTER);
        clickWhenVisible(device, By.res(SETTINGS_SYNC_CENTER), "settings sync-center row");
        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(
                By.res(SYNC_CENTER_ROOT).hasDescendant(By.res("sync_center_overview"))), WAIT_MS),
                "Sync Center overview did not load");
    }

    /** An unconfigured workspace exercises the conflicts pane with no active session. */
    @Test
    public void syncCenterOpen() {
        List<Metric> metrics = journeyMetrics();
        metrics.add(new TraceSectionMetric("lomoConflictsTabToPane",
                TraceSectionMetric.Mode.First.INSTANCE, "conflictsTabToPane", false));
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openSyncCenter(device);
                    Trace.beginSection("lomoConflictsTabToPane");
                    try {
                        clickWhenVisible(device, By.res(SYNC_CENTER_TAB_CONFLICTS), "conflicts tab");
                        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(
                                By.res("sync_center_conflict_list").hasDescendant(
                                        By.res("sync_center_conflict_session_absent"))), WAIT_MS),
                                "the conflict-free workspace did not show the empty conflicts pane");
                    } finally {
                        Trace.endSection();
                    }
                    backToMain(device);
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    /** The system chooser opens on text fallback too. Check each published image outside timing. */
    @Test
    public void shareCardRender() {
        String[] marker = new String[1];
        ShareCardEvidence images = new ShareCardEvidence();
        List<Metric> metrics = journeyMetrics();
        metrics.add(new TraceSectionMetric("lomoShareMenuToChooser",
                TraceSectionMetric.Mode.First.INSTANCE, "shareMenuToChooser", false));
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    images.verifyPreviousShare();
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    marker[0] = createMemo(scope.getDevice(), "share menu sample");
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    Trace.beginSection("lomoShareMenuToChooser");
                    try {
                        memoAction(device, marker[0], MEMO_ACTION_SHARE_MENU, MEMO_ACTION_SHARE);
                        BenchmarkWaits.requireSatisfied(
                                device.wait(Until.hasObject(By.pkg(INTENT_RESOLVER_PACKAGE)), WAIT_MS),
                                "the system Sharesheet did not open");
                    } finally {
                        Trace.endSection();
                    }
                    images.chooserOpened();
                    device.pressBack();
                    waitMain(device);
                    return Unit.INSTANCE;
                });
        images.verifyPreviousShare();
    }

    /** Cold launch with a persistent unresolved Markdown conflict, then expand the real diff. */
    @Test
    public void conflictDialogShow() {
        String file = Objects.requireNonNull(arg("conflictFile", null), "missing fixture path");
        String local = Objects.requireNonNull(arg("localWitness", null), "missing original line");
        String remote = Objects.requireNonNull(arg("remoteWitness", null), "missing remote line");
        BySelector filename = By.text(file).hasAncestor(By.res(SYNC_CONFLICT_ROOT));
        BySelector diff = By.res(SYNC_CONFLICT_ROOT)
                .hasDescendant(By.text(Pattern.compile("^- .*" + Pattern.quote(local) + ".*")))
                .hasDescendant(By.text("+ " + remote));
        List<Metric> metrics = journeyMetrics();
        metrics.add(new TraceSectionMetric("lomoConflictLaunchToDialog",
                TraceSectionMetric.Mode.First.INSTANCE, "conflictLaunchToDialog", false));
        metrics.add(new TraceSectionMetric("lomoConflictExpandToDiff",
                TraceSectionMetric.Mode.First.INSTANCE, "conflictExpandToDiff", false));
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.COLD, 5,
                LomoMacrobenchmark::prepareColdProcess,
                scope -> {
                    finishColdTraceSetup(scope);
                    UiDevice device = scope.getDevice();
                    Trace.beginSection("lomoConflictLaunchToDialog");
                    try {
                        launchTarget(scope, StartupMode.COLD, LaunchSurface.CONFLICT);
                        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(filename), WAIT_MS),
                                "the unresolved file was missing from the conflict dialog");
                    } finally {
                        Trace.endSection();
                    }
                    if (device.hasObject(diff)) throw new IllegalStateException("diff was already expanded");
                    Trace.beginSection("lomoConflictExpandToDiff");
                    try {
                        clickWhenVisible(device, filename, "conflicting document");
                        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(diff), WAIT_MS),
                                "the conflict diff did not show both the local and remote lines");
                    } finally {
                        Trace.endSection();
                    }
                    device.pressBack();
                    BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(SYNC_CONFLICT_ROOT)), WAIT_MS),
                            "conflict dialog did not close");
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    /** Foreground frames around a component ping. No widget host or RemoteViews update. */
    @Test
    public void widgetRefresh() {
        List<Metric> metrics = journeyMetrics();
        metrics.add(new WidgetDispatchMetric());
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    waitMain(scope.getDevice());
                    Trace.beginSection(WidgetDispatchMetric.SECTION);
                    try {
                        String output = shellText("am broadcast -a " + WIDGET_PING_ACTION
                                + " -n " + WIDGET_RECEIVER);
                        if (!output.contains("Broadcast completed:")) {
                            throw new IllegalStateException("Missing widget broadcast completion");
                        }
                    } catch (IOException error) {
                        throw new IllegalStateException("widget ping failed", error);
                    } finally {
                        Trace.endSection();
                    }
                    return Unit.INSTANCE;
                });
    }

    /** Single-device page-open frames only. Two-device discovery and transfer run under @lan_pair. */
    @Test
    public void lanShareOpen() {
        String[] marker = new String[1];
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE,
                journeyMetrics(),
                compilationMode(),
                StartupMode.WARM,
                5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    marker[0] = createMemo(scope.getDevice(), "share menu sample");
                    return Unit.INSTANCE;
                },
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    memoAction(device, marker[0], MEMO_ACTION_SHARE_MENU, MEMO_ACTION_LAN_SHARE);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(By.res(LAN_SHARE_ROOT)), WAIT_MS),
                            "the LAN share page did not open");
                    backToMain(device);
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    /** A new setup restores absolute rank zero before each measured 90+ row round trip. */
    @Test
    public void scrollLongPaging() {
        List<Metric> metrics = journeyMetrics();
        metrics.add(new PagingDistanceMetric());
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    returnToListStart(scope.getDevice());
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    int first = visibleMemoRank(device);
                    if (first != 0) {
                        throw new IllegalStateException("Paging did not start at rank zero: " + first);
                    }
                    Rect bounds = feedSwipeLane(device);
                    int current = first;
                    for (int burst = 0; burst < PagingDistanceMetric.MAX_BURSTS
                            && current - first < PagingDistanceMetric.MIN_ROWS; burst++) {
                        flingFeedBurst(device, bounds, Direction.DOWN);
                        current = visibleMemoRank(device);
                    }
                    if (current - first < PagingDistanceMetric.MIN_ROWS) {
                        throw new IllegalStateException("Paging reached only " + first + ".." + current);
                    }
                    Trace.beginSection(PagingDistanceMetric.RETURN_PREFIX + (current - first));
                    try {
                        flingFeedBurst(device, bounds, Direction.UP);
                        if (visibleMemoRank(device) >= current) {
                            throw new IllegalStateException("Paging did not move back towards the start");
                        }
                    } finally {
                        Trace.endSection();
                    }
                    return Unit.INSTANCE;
                });
    }

    private static AnchorMatch visibleMemoRow(UiDevice device) {
        AnchorMatch row = device.wait(ignored -> snapshotMatch(device, MEMO_POSITION_ID), WAIT_MS);
        if (row == null) {
            throw new IllegalStateException("no materialized list position. "
                    + describeMatches(device, Pattern.compile("^benchmark_.*_root$")));
        }
        return row;
    }

    private static int visibleMemoRank(UiDevice device) {
        return Integer.parseInt(visibleMemoRow(device).id.substring(MEMO_POSITION_PREFIX.length()));
    }

    private static void returnToListStart(UiDevice device) {
        waitMain(device);
        // Reordering can leave only the bottom edge of row zero on screen.
        BySelector header = By.res(MEMO_POSITION_PREFIX + "0").hasDescendant(By.res(MEMO_MENU_BUTTON_ID));
        if (device.hasObject(header)) return;
        UiObject2 ball = Objects.requireNonNull(device.wait(
                Until.findObject(By.res(MAIN_CREATE_FAB)), WAIT_MS), "missing top gesture");
        Rect bounds = ball.getVisibleBounds();
        if (!device.swipe(bounds.centerX(), bounds.centerY(),
                bounds.centerX(), bounds.centerY() - bounds.height() * 2, 12)) {
            throw new IllegalStateException("failed to inject the return-to-top gesture");
        }
        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(header), WAIT_MS),
                "list failed to return to the first card's header");
    }

    private static UiObject2 feedList(UiDevice device) {
        return Objects.requireNonNull(device.wait(Until.findObject(
                By.scrollable(true).hasDescendant(By.res(MEMO_POSITION_ID))), WAIT_MS),
                "no scrollable feed containing materialized rows");
    }

    private static Rect feedSwipeLane(UiDevice device) {
        // A frame stall between DOWN and the first MOVE can convert a card swipe to a
        // long press. Use the list's actual content inset, outside card and attachment actions.
        return feedInset(feedList(device).getVisibleBounds(), visibleMemoRow(device).bounds);
    }

    private static Rect setFeedGestureMargins(UiDevice device, UiObject2 list) {
        Rect viewport = list.getVisibleBounds();
        Rect lane = feedInset(viewport, visibleMemoRow(device).bounds);
        int margin = viewport.height() / 5;
        list.setGestureMargins(0, margin, viewport.right - lane.right, margin);
        return viewport;
    }

    private static Rect feedInset(Rect viewport, Rect row) {
        if (!Rect.intersects(viewport, row) || row.left <= viewport.left + 1) {
            throw new IllegalStateException("no feed inset between " + viewport + " and " + row);
        }
        return new Rect(viewport.left, viewport.top, row.left, viewport.bottom);
    }

    private static void flingFeedBurst(UiDevice device, Rect bounds, Direction direction) {
        // Repeated UiObject2 flings wait for accessibility idle between every two gestures.
        // Inject quick releases in the same viewport, then sample the new materialized rows.
        int x = bounds.centerX();
        int top = bounds.top + bounds.height() / 6;
        int bottom = bounds.bottom - bounds.height() / 6;
        boolean forward = direction == Direction.DOWN;
        for (int i = 0; i < PagingDistanceMetric.SWIPES_PER_BURST; i++) {
            Trace.beginSection(forward ? PagingDistanceMetric.FORWARD : PagingDistanceMetric.BACK);
            try {
                if (!device.swipe(x, forward ? bottom : top, x, forward ? top : bottom, 18)) {
                    throw new IllegalStateException("Failed to inject feed fling " + i);
                }
            } finally {
                Trace.endSection();
            }
            SystemClock.sleep(120);
        }
    }

    @Test
    public void feedColdScroll() {
        String workspaceId = benchmarkWorkspaceId();
        String marker = seedPhotoCard();
        List<Metric> metrics = feedImageMetrics(ImageScrollMetric.Entry.FEED_LAUNCH);
        metrics.add(coldCacheClearMetric("thumbs"));
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.COLD, 3,
                LomoMacrobenchmark::prepareColdProcess,
                scope -> {
                    clearDerivedCache(scope, workspaceId, "thumbs");
                    exercisePhotoFeed(scope.getDevice(), marker,
                            () -> launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN));
                    return Unit.INSTANCE;
                });
    }

    @Test
    public void feedRevisit() {
        benchmarkWorkspaceId();
        String marker = seedPhotoCard();
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, feedImageMetrics(ImageScrollMetric.Entry.FEED_RETURN), compilationMode(),
                StartupMode.WARM, 3,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    returnToListStart(device);
                    firstPhotoOnCard(device, marker, MEDIA_HYDRATE_WAIT_MS);
                    openDrawerTo(device, DRAWER_SETTINGS);
                    BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(By.res(SETTINGS_ROOT)), WAIT_MS),
                            "settings did not open before feed revisit");
                    BenchmarkWaits.requireSatisfied(device.wait(Until.gone(committedCard(marker)), WAIT_MS),
                            "photo card remained visible during navigation");
                    SystemClock.sleep(TimeUnit.SECONDS.toMillis(61));
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    UiObject2 back = Objects.requireNonNull(device.findObject(By.res(SETTINGS_BACK_BUTTON)),
                            "settings no longer active before feed revisit");
                    exercisePhotoFeed(device, marker, back::click);
                    return Unit.INSTANCE;
                });
    }

    /** Use the same committed photo in all rounds, even when earlier journeys added text-only cards. */
    private static String seedPhotoCard() {
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        awaitLaunchSurface(true);
        return createMemo(device, photo(0));
    }

    private static List<Metric> feedImageMetrics(ImageScrollMetric.Entry entry) {
        List<Metric> metrics = journeyMetrics();
        metrics.add(new TraceSectionMetric(ImageScrollMetric.FEED_OPEN, TraceSectionMetric.Mode.First.INSTANCE,
                "feedFirstImage", false));
        metrics.add(new ImageScrollMetric(entry));
        return metrics;
    }

    private static void exercisePhotoFeed(UiDevice device, String marker, Runnable enter) {
        Trace.beginSection(ImageScrollMetric.FEED_OPEN);
        try {
            enter.run();
            firstPhotoOnCard(device, marker, MEDIA_HYDRATE_WAIT_MS);
        } finally {
            Trace.endSection();
        }
        Trace.beginSection(ImageScrollMetric.FEED_SCROLL);
        try {
            scrollMemoList(device);
            firstPhotoOnCard(device, marker, MEDIA_HYDRATE_WAIT_MS);
        } finally {
            Trace.endSection();
        }
    }

    /** Cold disk and process caches. No prewarm is allowed before the measured first image. */
    @Test
    public void galleryColdScroll() {
        String workspaceId = benchmarkWorkspaceId();
        List<Metric> metrics = galleryMetrics();
        metrics.add(coldCacheClearMetric("thumbs"));
        metrics.add(new TraceSectionMetric("lomoGalleryLaunchToFeed",
                TraceSectionMetric.Mode.First.INSTANCE, "galleryLaunchToFeed", false));
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.COLD, 3,
                LomoMacrobenchmark::prepareColdProcess,
                scope -> {
                    clearDerivedCache(scope, workspaceId, "thumbs");
                    Trace.beginSection("lomoGalleryLaunchToFeed");
                    try {
                        launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN);
                        awaitLaunchSurface(true);
                    } finally {
                        Trace.endSection();
                    }
                    exerciseGallery(scope.getDevice());
                    return Unit.INSTANCE;
                });
    }

    /** Keep the minute of inactivity out of the displayed frame and rendering measurements. */
    @Test
    public void galleryRevisit() {
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, galleryMetrics(), compilationMode(), StartupMode.WARM, 3,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    openGalleryWithImages(device);
                    device.pressBack();
                    waitMain(device);
                    SystemClock.sleep(TimeUnit.SECONDS.toMillis(61));
                    return Unit.INSTANCE;
                },
                scope -> {
                    exerciseGallery(scope.getDevice());
                    return Unit.INSTANCE;
                });
    }

    private static List<Metric> galleryMetrics() {
        List<Metric> metrics = journeyMetrics();
        metrics.add(new TraceSectionMetric(ImageScrollMetric.GALLERY_OPEN,
                TraceSectionMetric.Mode.First.INSTANCE, "galleryFirstImage", false));
        metrics.add(new ImageScrollMetric(ImageScrollMetric.Entry.GALLERY));
        return metrics;
    }

    /** Resolve the mounted corpus before compilation. Never glob over inactive workspaces. */
    private static String benchmarkWorkspaceId() {
        String root = arg("workspaceRoot", DEFAULT_WORKSPACE_ROOT);
        String direct = "/data/user/0/" + TARGET_PACKAGE + "/files/lomo-perf-direct";
        if (!root.equals(DEFAULT_WORKSPACE_ROOT) && !root.equals(direct)) {
            throw new IllegalArgumentException("Unrecognized benchmark workspace " + root);
        }
        String expected = root.equals(direct) ? root
                : "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2F"
                        + DEFAULT_WORKSPACE_NAME;
        try {
            String marker = benchmarkMarkerCheck(root);
            if (root.equals(direct)) runAsTarget(marker);
            else shellText(marker);
            shellText("am start -S -W -n " + TARGET_PACKAGE + "/.MainActivity");
            org.json.JSONObject facts = new DeviceProbe("workspace_identity", run -> "")
                    .await().getJSONObject("facts");
            String id = facts.getString("workspaceId");
            if (!expected.equals(facts.getString("location")) || !id.matches("ws-[0-9a-f]{64}")) {
                throw new IllegalStateException("Unexpected workspace for the benchmark corpus");
            }
            return id;
        } catch (IOException | org.json.JSONException error) {
            throw new IllegalStateException("Cannot identify benchmark workspace", error);
        }
    }

    private static String benchmarkMarkerCheck(String root) {
        String marker = root + "/.lomo-benchmark";
        return "set -e; test -d " + root + "; test ! -L " + root + "; "
                + "test -f " + marker + "; test ! -L " + marker + "; "
                + "test \"$(cat " + marker + ")\" = lomo-benchmark-v1; ";
    }

    private static Metric coldCacheClearMetric(String kind) {
        return new TraceSectionMetric("lomoClearDerived_" + kind,
                TraceSectionMetric.Mode.First.INSTANCE, "coldCacheClear", false);
    }

    // On Android 15+, the first broadcast after compilation un-stops the package
    // and can dispatch BOOT_COMPLETED. Let that broadcast and its asynchronously
    // enqueued jobs settle before AndroidX drops shaders, force-stops and checks
    // for a cold process. Later iterations already have a running target.
    private static Unit prepareColdProcess(MacrobenchmarkScope scope) {
        if (Build.VERSION.SDK_INT >= 35 && Integer.valueOf(0).equals(scope.getIteration())) {
            scope.dropShaderCache();
            try {
                String result = shellText("cmd activity wait-for-broadcast-barrier");
                if (!result.contains("Test barrier passed")) {
                    throw new IllegalStateException("Could not drain initial broadcasts: " + result);
                }
            } catch (IOException error) {
                throw new IllegalStateException("Cannot prepare cold process", error);
            }
            SystemClock.sleep(INTERACTION_SETTLE_MS);
        }
        return Unit.INSTANCE;
    }

    // AndroidX 1.5 can start its tracing receiver after the COLD process check. Its trace
    // file must be flushed before stopping that process. A zero-byte entry in the combined
    // archive prevents the frame timeline from being imported by the trace processor.
    private static void finishColdTraceSetup(MacrobenchmarkScope scope) {
        try {
            String pid = shellText("pidof " + TARGET_PACKAGE + " || test $? -eq 1").trim();
            if (pid.isEmpty()) return;
            String response = shellText("am broadcast -a androidx.tracing.profiler.action.FLUSH_TRACES_GET_PATH"
                    + " -n " + TARGET_PACKAGE + "/androidx.tracing.profiler.ConnectedProfilerTracingReceiver");
            if (!response.contains("Broadcast completed: result=2, data=")) {
                throw new IllegalStateException("Unexpected live target before cold launch: " + response);
            }
            scope.killProcess();
        } catch (IOException error) {
            throw new IllegalStateException("Cannot finish cold tracing setup", error);
        }
    }

    private static void clearDerivedCache(MacrobenchmarkScope scope, String workspaceId, String kind) {
        if (!kind.equals("thumbs") && !kind.equals("search")) {
            throw new IllegalArgumentException("not a derived cache: " + kind);
        }
        finishColdTraceSetup(scope);
        String stopped = "if pidof " + TARGET_PACKAGE + "; then exit 1; else test $? -eq 1; fi; ";
        String script = "set -e; " + stopped + "root=files/lomo-engine/v1/control/session/" + workspaceId + "; "
                + "d=$root/cache/.lomo-sqlite; test ! -L \"$root\"; test ! -L \"$root/cache\"; "
                + "test ! -L \"$d\"; test -f \"$d/store.db\"; "
                + "rm -rf \"$d/" + kind + "\"; test ! -e \"$d/" + kind + "\"; "
                + (kind.equals("thumbs") ? "rm -rf cache/image_cache; test ! -e cache/image_cache;" : "")
                + stopped + "echo cleared";
        Trace.beginSection("lomoClearDerived_" + kind);
        try {
            String proof = runAsTarget(script).trim();
            if (!proof.equals("cleared")) {
                throw new IllegalStateException("No verified projection cache for " + kind + ": " + proof);
            }
        } finally {
            Trace.endSection();
        }
    }

    private static void openGalleryWithImages(UiDevice device) {
        UiObject2 entry = settledDrawerEntry(device, DRAWER_GALLERY);
        Trace.beginSection(ImageScrollMetric.GALLERY_OPEN);
        try {
            entry.click();
            awaitVisibleSurface(GALLERY_ROOT, GALLERY_IMAGE_READY, MEDIA_HYDRATE_WAIT_MS);
        } finally {
            Trace.endSection();
        }
    }

    private static void exerciseGallery(UiDevice device) {
        openGalleryWithImages(device);
        String first = Objects.requireNonNull(snapshotMatch(device, GALLERY_CELL_ID), "missing gallery cell").id;
        Trace.beginSection(ImageScrollMetric.GALLERY_SCROLL);
        try {
            for (int i = 0; i < 3; i++) scrollGallery(device, Direction.DOWN, 0.85f);
            BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(first)), WAIT_MS),
                    "gallery did not move beyond its first cell");
            awaitVisibleSurface(GALLERY_ROOT, GALLERY_IMAGE_READY, MEDIA_HYDRATE_WAIT_MS);
            for (int i = 0; i < 2; i++) scrollGallery(device, Direction.UP, 0.85f);
            awaitVisibleSurface(GALLERY_ROOT, GALLERY_IMAGE_READY, MEDIA_HYDRATE_WAIT_MS);
        } finally {
            Trace.endSection();
        }
        device.pressBack();
        waitMain(device);
    }

    private static void scrollGallery(UiDevice device, Direction direction, float distance) {
        UiObject2 root = Objects.requireNonNull(device.wait(
                Until.findObject(By.res(GALLERY_ROOT)), WAIT_MS), "gallery root lost");
        // A tile can itself be a horizontal pager. The grid contains whole tiles.
        UiObject2 grid = Objects.requireNonNull(root.findObject(
                By.scrollable(true).hasDescendant(By.res(GALLERY_CELL_ID))), "no scrollable gallery");
        // The full-height LazyColumn extends behind the app bar. Starting the
        // return swipe there dispatches input without moving any image.
        grid.setGestureMarginPercentage(0.22f);
        int height = grid.getVisibleBounds().height();
        List<AnchorMatch> before = activeAnchors(GALLERY_CELL_ID);
        if (before.isEmpty() || height <= 0) throw new IllegalStateException("Empty gallery before swipe");
        Trace.beginSection(direction == Direction.DOWN ? ImageScrollMetric.GALLERY_FORWARD : ImageScrollMetric.GALLERY_BACK);
        try {
            grid.scroll(direction, distance);
        } finally {
            Trace.endSection();
        }
        // A swipe traverses nearly half the viewport. Track a common image in
        // the overlap, allowing clipping but excluding small layout corrections.
        BenchmarkWaits.requireSatisfied(device.wait(ignored ->
                anchorsMoved(GALLERY_CELL_ID, before, direction, height), WAIT_MS), "No gallery progress " + direction);
    }

    private static List<AnchorMatch> activeAnchors(Pattern selector) {
        AccessibilityNodeInfo window = InstrumentationRegistry.getInstrumentation()
                .getUiAutomation().getRootInActiveWindow();
        List<AnchorMatch> cells = new ArrayList<>();
        if (window != null && TARGET_PACKAGE.equals(window.getPackageName())) {
            collectResMatches(window, selector, cells);
            cells.removeIf(cell -> cell.bounds.isEmpty());
        }
        return cells;
    }

    private static boolean anchorsMoved(
            Pattern selector, List<AnchorMatch> before, Direction direction, int height) {
        for (AnchorMatch now : activeAnchors(selector)) {
            for (AnchorMatch previous : before) {
                if (!previous.id.equals(now.id)) continue;
                int delta = previous.bounds.centerY() - now.bounds.centerY();
                if ((direction == Direction.DOWN ? delta : -delta) > height / 8) return true;
            }
        }
        return false;
    }

    @Test
    public void scrollUnderBackgroundLoad() {
        measureBackgroundScroll(BackgroundProbe.RECONCILE);
    }

    @Test
    public void scrollDuringSync() {
        measureBackgroundScroll(BackgroundProbe.SYNC);
    }

    @Test
    public void scrollDuringMediaSweep() {
        measureBackgroundScroll(BackgroundProbe.SWEEP);
    }

    private void measureBackgroundScroll(BackgroundProbe probe) {
        List<Metric> metrics = journeyMetrics();
        metrics.add(probe.metric());
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.WARM, 3,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    returnToListStart(scope.getDevice());
                    if (probe == BackgroundProbe.RECONCILE) makeWorkspaceDirty();
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    int start = visibleMemoRank(device);
                    // Resolve accessibility bounds before work starts. Idle waits are not gestures.
                    probe.scroll(device, feedSwipeLane(device));
                    if (visibleMemoRank(device) <= start) {
                        throw new IllegalStateException("background-load scroll did not advance");
                    }
                    return Unit.INSTANCE;
                });
    }

    /** Measure the upper bound from the last input event through observable durable storage. */
    @Test
    public void editorTypingAutosave() {
        measureDraft(DraftLatencyMetric.Source.APP_KEYS);
    }

    /** Explicitly selected on installations with a visible US English AOSP keyboard. */
    @Test
    public void editorImeAutosave() {
        benchmarkWorkspaceId();
        measureDraft(DraftLatencyMetric.Source.IME_TOUCHES);
    }

    private void measureDraft(DraftLatencyMetric.Source source) {
        List<Metric> metrics = journeyMetrics();
        metrics.add(new DraftLatencyMetric(source));
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.WARM, 5,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    dismissInputMethod(scope.getDevice());
                    return Unit.INSTANCE;
                },
                scope -> {
                    UiDevice device = scope.getDevice();
                    clickWhenVisible(device, By.res(MAIN_CREATE_FAB), "create memo");
                    clickWhenVisible(device, By.res(INPUT_EDITOR), "draft editor");
                    waitForFocusedInput(device);
                    emptyDraftEditor(device);
                    // Both sources keep the marker width fixed across iterations.
                    boolean ime = source == DraftLatencyMetric.Source.IME_TOUCHES;
                    Consumer<Character> send = ime
                            ? new LatinImeKeyboard(device, WAIT_MS)::tap : LomoMacrobenchmark::typeCharacter;
                    String marker = ime ? alphabeticMarker() : "draft" + ThreadLocalRandom.current().nextLong(
                            1_000_000_000_000L, 10_000_000_000_000L);
                    String draft = (ime ? "hello\nworld\n" : "typing line one\nsecond line\n") + marker;
                    Trace.beginSection(DraftLatencyMetric.TYPE_PREFIX + draft.length());
                    try {
                        typeSequence(draft.substring(0, draft.length() - 1), send);
                        Trace.beginSection(DraftLatencyMetric.PERSIST);
                        try {
                            send.accept(draft.charAt(draft.length() - 1));
                            awaitDraft(draft);
                        } finally {
                            Trace.endSection();
                        }
                    } finally {
                        Trace.endSection();
                    }
                    typeSequence("\ndone", send);
                    clickWhenVisible(device, By.res(INPUT_SUBMIT), "submit draft");
                    BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(INPUT_SHEET_ROOT)), WAIT_MS),
                            "input sheet stayed open after submit");
                    UiObject2 card = requireCommittedText(device, marker);
                    for (String line : (draft + "\ndone").split("\n")) {
                        if (!card.hasObject(By.textContains(line))) {
                            throw new IllegalStateException("saved card is missing a line from the typed draft");
                        }
                    }
                    dismissInputMethod(device);
                    return Unit.INSTANCE;
                });
    }

    private static String alphabeticMarker() {
        StringBuilder text = new StringBuilder(12);
        for (int i = 0; i < 12; i++) text.append((char) ThreadLocalRandom.current().nextInt('a', 'z' + 1));
        return text.toString();
    }

    private static void awaitDraft(String draft) {
        if (!draft.matches("[a-z0-9 \\n-]+")) throw new IllegalArgumentException("unexpected draft characters");
        // The preference stores a JSON string. Assert the complete text, including both line breaks.
        String expected = ("\"content\":" + org.json.JSONObject.quote(draft)).replace("\"", "\\\"");
        long deadline = SystemClock.uptimeMillis() + WAIT_MS;
        while (SystemClock.uptimeMillis() < deadline) {
            String status = runAsTarget("if grep -aFq \"" + expected
                    + "\" files/datastore/lomo_prefs.preferences_pb; then echo persisted; fi");
            if (status.trim().equals("persisted")) return;
            SystemClock.sleep(50);
        }
        throw new IllegalStateException("the new draft was not persisted");
    }

    static String runAsTarget(String script) {
        if (script.indexOf('\'') >= 0) throw new IllegalArgumentException("unsafe shell argument");
        try {
            // AndroidX uses TCP sockets for stdio. The debug app UID can return output to
            // the invoking shell through a pipe, but cannot write to the shell's socket.
            // Keep the assignment separate from printf so set -e observes command failures.
            return shellText("result=$(run-as " + TARGET_PACKAGE + " sh -c 'set -e; " + script
                    + "')\nprintf '%s' \"$result\"");
        } catch (IOException error) {
            throw new IllegalStateException("instrumentation command failed", error);
        }
    }

    /** Cold index, settled 1–4 character fuzzy prefixes, Pinyin initials and a distinct CJK hit. */
    @Test
    public void searchPrefixFuzzy() {
        String workspaceId = benchmarkWorkspaceId();
        String[] markers = new String[3];
        List<Metric> metrics = journeyMetrics();
        metrics.add(coldCacheClearMetric("search"));
        metrics.add(new SearchLatencyMetric());
        metrics.add(new TraceSectionMetric("lomoSearchWarmup",
                TraceSectionMetric.Mode.First.INSTANCE, "searchWarmup", true));
        benchmarkRule.measureRepeated(
                TARGET_PACKAGE, metrics, compilationMode(), StartupMode.COLD, 3,
                scope -> {
                    launchTarget(scope, StartupMode.WARM, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    markers[2] = createMemo(device, "桂林山水");
                    markers[1] = createMemo(device, "八达岭长城游记");
                    markers[0] = createMemo(device, "quartz crystal");
                    return Unit.INSTANCE;
                },
                scope -> {
                    clearDerivedCache(scope, workspaceId, "search");
                    launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN);
                    UiDevice device = scope.getDevice();
                    clickWhenVisible(device, By.res(MAIN_SEARCH_BUTTON), "search");
                    clickWhenVisible(device, By.res(SEARCH_INPUT), "search input");
                    // The mode capsule only exists with an empty query and the keyboard open.
                    clickWhenVisible(device, By.res(SEARCH_MODE_TOGGLE), "fuzzy search");
                    String prefix = "quar";
                    waitForFocusedInput(device);
                    Trace.beginSection("lomoFirstFuzzyHit");
                    try {
                        typeCharacter(prefix.charAt(0));
                        waitForSearch(device, 1, markers[0]);
                    } finally {
                        Trace.endSection();
                    }
                    for (int length = 2; length <= prefix.length(); length++) {
                        typeCharacter(prefix.charAt(length - 1));
                        waitForSearch(device, length, markers[0]);
                    }
                    setSearchText(device, "bdlcc");
                    waitForSearch(device, 5, markers[1]);
                    setSearchText(device, "桂林");
                    waitForSearch(device, 2, markers[2]);
                    backToMain(device);
                    return Unit.INSTANCE;
                });
    }

    private static void setSearchText(UiDevice device, String text) {
        UiObject2 input = Objects.requireNonNull(device.wait(
                Until.findObject(By.clazz("android.widget.EditText")), WAIT_MS), "missing query editor");
        input.setText(text);
    }

    private static void waitForSearch(UiDevice device, int length, String marker) {
        Objects.requireNonNull(device.wait(Until.findObject(
                By.res("benchmark_search_fuzzy_ready_" + length)), MEDIA_HYDRATE_WAIT_MS),
                "fuzzy results for prefix length " + length + " did not settle");
        requireCommittedText(device, marker);
    }

    private static UiObject2 requireCommittedText(UiDevice device, String marker) {
        return Objects.requireNonNull(device.wait(Until.findObject(
                By.res(MEMO_CARD_ID).hasDescendant(By.textContains(marker))), WAIT_MS),
                "expected committed card absent: " + marker);
    }

    /**
     * One-shot DocumentsUI grant for a pre-pushed SAF corpus — NOT a benchmark scenario: xtask
     * invokes it via `-P...class=com.lomo.benchmark.LomoMacrobenchmark#prepareWorkspace` after
     * `adb push` so the app takes the persistable tree permission and reconciles the corpus
     * before any scenario runs. Fails closed when the picker, the folder row, or the index
     * never materialize.
     */
    @Test
    public void prepareWorkspace() throws IOException {
        UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        String workspaceName =
                InstrumentationRegistry.getArguments()
                        .getString("workspaceName", DEFAULT_WORKSPACE_NAME);
        Intent intent = launchIntent().addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
        InstrumentationRegistry.getInstrumentation().getContext().startActivity(intent);
        UiObject2 cta = device.wait(Until.findObject(By.text("Go to Settings")), WAIT_MS);
        if (cta == null) {
            // Workspace already configured — a previous injection may already be active, but
            // "a workspace exists" is not proof the pushed corpus is the active root: a stale
            // grant to a different folder would still reach a memo list and silently
            // misattribute every measurement this run records. Verify the committed root
            // resolves to the pushed folder name through the production Settings screen, switching
            // explicitly when this request targets a different root.
            //
            // A prior BDD or Direct workspace may be empty. Verify the root before
            // requiring corpus content, or a stale selection can consume the entire index wait.
            waitMain(device);
            openDrawerTo(device, DRAWER_SETTINGS);
            Objects.requireNonNull(
                    device.wait(Until.findObject(By.res(SETTINGS_ROOT)), WAIT_MS),
                    "settings root anchor missing while verifying the active workspace");
            UiObject2 configuredRoot = device.wait(
                    Until.findObject(memoDirectoryRow(workspaceName)), NAV_SETTLE_MS);
            if (configuredRoot == null) {
                // --backend saf explicitly requests this corpus. A prior Direct/other-root
                // run must switch through the same Settings + DocumentsUI workflow as
                // onboarding, then wait for the selected root to commit before measuring.
                grantWorkspaceFromSettings(device, workspaceName);
                return;
            }
            UiObject2 back = device.wait(
                    Until.findObject(By.res(SETTINGS_BACK_BUTTON)), WAIT_MS);
            Objects.requireNonNull(back, "settings back anchor missing");
            back.click();
            awaitLaunchSurface(true);
            return;
        }
        driveWorkspaceGrant(device, workspaceName);
    }

    private static BySelector memoDirectoryRow(String workspaceName) {
        // The photo and audio directories can still name a previously selected corpus.
        return By.clickable(true).hasDescendant(By.text("Memo Directory"))
                .hasDescendant(By.text(workspaceName));
    }

    private static void awaitLaunchSurface(boolean requiresCard) {
        // A root-only match can end the trace during the frame that reports full display.
        // An unseeded launch can legitimately show setup or an empty list.
        awaitVisibleSurface(MAIN_ROOT, requiresCard ? MEMO_CARD_ID : MAIN_CONTENT_ID, INDEX_WAIT_MS);
    }

    // Never repair the stack or wait for all animations to become idle while
    // observing readiness. Require the visible child and root in one app window.
    private static void awaitVisibleSurface(String rootId, Pattern childId, long timeout) {
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        long deadline = SystemClock.uptimeMillis() + timeout;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            if (root != null && TARGET_PACKAGE.equals(root.getPackageName())
                    && visibleContent(root, false, rootId, childId)) return;
            SystemClock.sleep(32);
        }
        throw new IllegalStateException("Surface not ready: " + rootId + ", expected child: " + childId);
    }

    private static boolean visibleContent(
            AccessibilityNodeInfo node, boolean insideRoot, String rootId, Pattern childId) {
        String id = node.getViewIdResourceName();
        if (id != null && node.isVisibleToUser()) {
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            if (!bounds.isEmpty()) {
                if (rootId.equals(id)) {
                    insideRoot = true;
                } else if (insideRoot && childId.matcher(id).matches()) {
                    return true;
                }
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null && visibleContent(child, insideRoot, rootId, childId)) return true;
        }
        return false;
    }

    /**
     * The production first-install grant journey shared by `prepareWorkspace` and the A5
     * `startupOnboarding` scenario: onboarding CTA → Settings "Memo Directory" →
     * DocumentsUI folder pick → Allow → committed-root wait → first indexed memo card.
     * Unlike `prepareWorkspace` the CTA is mandatory — a caller on an already-configured
     * workspace would otherwise measure a no-op and fabricate an onboarding number.
     */
    private static void driveWorkspaceGrant(UiDevice device, String workspaceName)
            throws IOException {
        UiObject2 cta = device.wait(Until.findObject(By.text("Go to Settings")), WAIT_MS);
        Objects.requireNonNull(
                cta,
                "onboarding 'Go to Settings' CTA missing — the app is not on the "
                        + "first-install surface");
        cta.click();
        grantWorkspaceFromSettings(device, workspaceName);
    }

    private static void grantWorkspaceFromSettings(UiDevice device, String workspaceName)
            throws IOException {
        UiObject2 memoDirectory = device.wait(
                Until.findObject(By.text("Memo Directory")), WAIT_MS);
        Objects.requireNonNull(memoDirectory, "Memo Directory settings row missing");
        memoDirectory.click();

        grantPushedFolderInDocumentsUi(device, workspaceName);

        // The confirmation button's accessibility text is all-caps on this API level
        // ("ALLOW") — match case-insensitively so older "Allow" variants still resolve.
        UiObject2 allow = device.wait(
                Until.findObject(By.text(Pattern.compile("(?i)^allow$"))), WAIT_MS);
        Objects.requireNonNull(allow, "DocumentsUI grant dialog Allow button missing");
        Trace.beginSection("lomoWorkspaceActivation");
        try {
            allow.click();
            UiObject2 settingsRoot = device.wait(
                    Until.findObject(By.res(SETTINGS_ROOT)), WAIT_MS);
            Objects.requireNonNull(settingsRoot, "settings root missing after SAF grant");
            // Wait for the committed root before publishing activation duration. The
            // independent workspace_empty flow covers leaving before this commit.
            Objects.requireNonNull(
                    device.wait(Until.findObject(memoDirectoryRow(workspaceName)), INDEX_WAIT_MS),
                    "memo directory never committed after SAF grant of " + workspaceName);
            device.pressBack();
            awaitLaunchSurface(true);
        } finally {
            Trace.endSection();
        }
    }

    /**
     * Package-state reset for A5: `pm clear` drops the app's files/prefs AND the persisted
     * SAF tree grant (package-scoped), and removing the pushed corpus' `.lomo` store makes
     * the next reconcile write-bound — the true first-mount shape, not a re-attach.
     */
    private static void resetToFirstInstall() {
        String root = InstrumentationRegistry.getArguments()
                .getString("workspaceRoot", DEFAULT_WORKSPACE_ROOT);
        if (!DEFAULT_WORKSPACE_ROOT.equals(root)) {
            throw new IllegalArgumentException("Unrecognized first-install workspace " + root);
        }
        try {
            shellText(benchmarkMarkerCheck(root));
            String cleared = shellText("pm clear " + TARGET_PACKAGE);
            if (!"Success".equals(cleared.trim())) {
                throw new IOException("first-install app reset did not succeed: " + cleared);
            }
            shellText("rm -rf \"" + root + "/.lomo\"\ntest ! -e \"" + root + "/.lomo\"");
        } catch (IOException error) {
            throw new IllegalStateException("first-install reset failed", error);
        }
    }

    /**
     * Collect indexed startup and the full journey independently. AndroidX stops at
     * the stability target or the iteration limit. A file alone proves neither
     * convergence nor that one collection contains all rules from the other.
     */
    @Test
    public void profileGen() {
        baselineProfileRule.collectWithResults(
                TARGET_PACKAGE,
                /* maxIterations */ 15,
                /* stableIterations */ 3,
                /* outputFilePrefix */ "lomo-startup",
                /* includeInStartupProfile */ true,
                scope -> {
                    scope.pressHome();
                    launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN);
                    awaitLaunchSurface(true);
                    return Unit.INSTANCE;
                });
        baselineProfileRule.collectWithResults(
                TARGET_PACKAGE,
                /* maxIterations */ 15,
                /* stableIterations */ 3,
                /* outputFilePrefix */ "lomo-cuj",
                /* includeInStartupProfile */ false,
                scope -> {
                    launchTarget(scope, StartupMode.COLD, LaunchSurface.MAIN);
                    awaitLaunchSurface(true);
                    UiDevice device = scope.getDevice();
                    scrollMemoList(device);

                    // Drawer open/close (no navigation — the journey stays on main).
                    UiObject2 drawerButton = device.wait(
                            Until.findObject(By.res(MAIN_DRAWER_BUTTON)), WAIT_MS);
                    Objects.requireNonNull(drawerButton, "drawer button anchor missing");
                    drawerButton.click();
                    Objects.requireNonNull(
                            device.wait(Until.findObject(By.res(DRAWER_SETTINGS)), WAIT_MS),
                            "drawer never rendered (settings entry missing)");
                    device.pressBack();
                    BenchmarkWaits.requireSatisfied(
                            device.wait(
                                    Until.gone(By.res(DRAWER_SETTINGS)), WAIT_MS),
                            "drawer stayed open after back press");

                    // Filter sheet open/close.
                    UiObject2 filterButton = device.wait(
                            Until.findObject(By.res(MAIN_FILTER_BUTTON)), WAIT_MS);
                    Objects.requireNonNull(filterButton, "filter button anchor missing");
                    filterButton.click();
                    Objects.requireNonNull(
                            device.wait(
                                    Until.findObject(By.res(FILTER_SHEET_ROOT)), WAIT_MS),
                            "filter sheet root anchor missing");
                    device.pressBack();
                    BenchmarkWaits.requireSatisfied(
                            device.wait(
                                    Until.gone(By.res(FILTER_SHEET_ROOT)), WAIT_MS),
                            "filter sheet stayed open after back press");

                    // Search for this iteration's acknowledged write. Older copies of the
                    // same text must not satisfy the check while the query is being refreshed.
                    String marker = createMemo(device, "benchmark profile journey");
                    // Search surface + real keystrokes through the debounced pipeline. With
                    // the input focused, one back press may only dismiss the IME — press
                    // again until the search surface is actually gone so the main screen
                    // (and its FAB anchor) is reachable.
                    UiObject2 searchButton = device.wait(
                            Until.findObject(By.res(MAIN_SEARCH_BUTTON)), WAIT_MS);
                    Objects.requireNonNull(searchButton, "main search anchor missing");
                    searchButton.click();
                    Objects.requireNonNull(
                            device.wait(Until.findObject(By.res(SEARCH_ROOT)), WAIT_MS),
                            "search root anchor missing");
                    UiObject2 input = device.wait(
                            Until.findObject(By.res(SEARCH_INPUT)), WAIT_MS);
                    Objects.requireNonNull(input, "search input anchor missing");
                    input.click();
                    typeIntoEditor(device, "profile journey");
                    Objects.requireNonNull(device.wait(Until.findObject(
                            By.res(SEARCH_ROOT).hasDescendant(
                                    committedCard(marker))),
                            MEDIA_HYDRATE_WAIT_MS), "newly submitted memo missing from search results");
                    device.pressBack();
                    if (!Boolean.TRUE.equals(
                            device.wait(Until.gone(By.res(SEARCH_ROOT)), 2_000))) {
                        device.pressBack();
                        BenchmarkWaits.requireSatisfied(
                                device.wait(Until.gone(By.res(SEARCH_ROOT)), WAIT_MS),
                                "search surface stayed open after back presses");
                    }

                    for (String[] destination : new String[][] {
                            {DRAWER_DAILY_REVIEW, DAILY_REVIEW_ROOT},
                            {DRAWER_STATISTICS, STATISTICS_ROOT}}) {
                        openDrawerTo(device, destination[0]);
                        Objects.requireNonNull(device.wait(
                                Until.findObject(By.res(destination[1])), WAIT_MS),
                                "profile destination did not render: " + destination[1]);
                        backToMain(device);
                        waitMain(device);
                    }
                    openGalleryWithImages(device);
                    backToMain(device);
                    waitMain(device);
                    return Unit.INSTANCE;
                });
    }

    /** Navigates the OPEN_DOCUMENT_TREE picker into the pushed folder and selects it. */
    private static void grantPushedFolderInDocumentsUi(UiDevice device, String workspaceName)
            throws IOException {
        // DocumentsUI restores its last directory, including arbitrarily nested folders
        // from an earlier empty-workspace journey. Walk its real parent stack until the
        // target or Documents entry is visible; never press Back from the picker root.
        while (device.wait(Until.findObject(By.text(workspaceName)), NAV_SETTLE_MS) == null) {
            Objects.requireNonNull(
                    device.findObject(By.pkg(DOCUMENTS_UI)),
                    "workspace navigation left DocumentsUI before selecting " + workspaceName);
            UiObject2 documents = device.findObject(By.text("Documents"));
            if (documents != null) {
                clickWhenVisible(device, By.text("Documents"), "DocumentsUI Documents entry");
                break;
            }
            UiObject2 roots = device.findObject(By.desc("Show roots"));
            if (roots != null) {
                roots.click();
                clickWhenVisible(device, By.text("Documents"), "DocumentsUI Documents entry");
                break;
            }
            List<UiObject2> breadcrumbs = device.findObjects(
                    By.res(DOCUMENTS_UI, "breadcrumb_text"));
            if (breadcrumbs.size() < 2) {
                throw new IllegalStateException(
                        "DocumentsUI has no parent or root navigation for " + workspaceName);
            }
            String directory = breadcrumbs.get(breadcrumbs.size() - 1).getText();
            device.pressBack();
            BenchmarkWaits.requireSatisfied(
                    device.wait(Until.gone(By.res(DOCUMENTS_UI, "breadcrumb_text")
                            .text(directory)), WAIT_MS),
                    "DocumentsUI did not leave parent-navigation directory " + directory);
        }
        clickWhenVisible(
                device,
                By.text(workspaceName),
                "pushed corpus folder " + workspaceName + " in DocumentsUI");
        clickWhenVisible(
                device, By.text("USE THIS FOLDER"), "DocumentsUI USE THIS FOLDER action");
    }

    /**
     * Clicks the first `selector` match, re-resolving the node on every attempt:
     * DocumentsUI list rows re-bind while metadata loads, so a `UiObject2` resolved by
     * `findObject`/`wait` can go stale between resolution and `click()`
     * (`StaleObjectException` observed on emulator-5554). Each retry resolves a fresh
     * node; a row that never stays clickable fails closed at the scenario wait window.
     */
    private static void clickWhenVisible(UiDevice device, BySelector selector, String label) {
        long deadline = SystemClock.uptimeMillis() + WAIT_MS;
        while (true) {
            UiObject2 target = device.findObject(selector);
            if (target != null) {
                try {
                    target.click();
                    return;
                } catch (StaleObjectException recycled) {
                    // The row re-bound between resolve and click — fall through and
                    // re-resolve rather than treating a transient node recycle as a
                    // missing affordance.
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                throw new IllegalStateException(label + " never stayed clickable");
            }
            SystemClock.sleep(SETTLE_POLL_MS);
        }
    }

    /**
     * Back-navigates until the main list root resolves. Nav depth is not a fixed constant —
     * Sync Center sits two pushed levels under Settings, so a hardcoded pressBack count
     * either undershoots (still inside settings) or overshoots (exits the activity). The
     * bound keeps a truly stuck back stack from looping forever.
     */
    private static void backToMain(UiDevice device) {
        for (int backs = 0; backs < 6; backs++) {
            if (device.wait(Until.findObject(By.res(MAIN_ROOT)), NAV_SETTLE_MS) != null) {
                return;
            }
            device.pressBack();
        }
    }

    /**
     * Reaches the main list before a measured block interacts with main-screen anchors. A
     * WARM `startActivityAndWait` resumes the task's saved nav stack, so a route left pushed
     * by a previous scenario (or by a failed iteration's partial back-out) is still on top —
     * the main anchors never resolve while it is. Back-navigating to `MAIN_ROOT` first keeps
     * every scenario honest about starting from the production entry surface.
     */
    private static void ensureMain(UiDevice device) {
        // An in-flight pop keeps MAIN_ROOT absent for a few hundred ms — back-pressing
        // then would land on the main list itself and exit the activity. Give a normal
        // transition its window first; only a still-missing root gets stack repair.
        if (device.wait(Until.findObject(By.res(MAIN_ROOT)), NAV_SETTLE_MS) != null) {
            return;
        }
        backToMain(device);
        Objects.requireNonNull(
                device.wait(Until.findObject(By.res(MAIN_ROOT)), WAIT_MS),
                "main root anchor missing after back navigation");
    }

    private static UiObject2 waitMain(UiDevice device) {
        ensureMain(device);
        UiObject2 mainRoot = device.wait(Until.findObject(By.res(MAIN_ROOT)), INDEX_WAIT_MS);
        return Objects.requireNonNull(mainRoot, "main root anchor missing");
    }

    private static void scrollMemoList(UiDevice device) {
        awaitLaunchSurface(true);
        String firstCardId = Objects.requireNonNull(
                snapshotMatch(device, MEMO_CARD_ID), "no indexed memo card").id;
        int start = visibleMemoRank(device);
        // A single gesture can leave the bottom of a tall photo on screen. Keep a fixed
        // workload and enough overlap to verify a common row on every individual swipe.
        scrollFeed(device, Direction.DOWN);
        scrollFeed(device, Direction.DOWN);
        BenchmarkWaits.requireSatisfied(device.wait(
                Until.gone(By.res(firstCardId)), WAIT_MS), "scroll did not move the first memo offscreen");
        int advanced = visibleMemoRank(device);
        if (advanced <= start) throw new IllegalStateException("Feed position did not advance");
        scrollFeed(device, Direction.UP);
        scrollFeed(device, Direction.UP);
        if (visibleMemoRank(device) >= advanced) {
            throw new IllegalStateException("Feed position did not move back");
        }
    }

    private static void scrollFeed(UiDevice device, Direction direction) {
        UiObject2 list = feedList(device);
        Rect viewport = setFeedGestureMargins(device, list);
        List<AnchorMatch> before = activeAnchors(MEMO_POSITION_ID);
        if (before.isEmpty()) throw new IllegalStateException("Empty feed before swipe");
        Trace.beginSection(direction == Direction.DOWN ? ImageScrollMetric.FEED_FORWARD : ImageScrollMetric.FEED_BACK);
        try {
            list.scroll(direction, 0.9f);
        } finally {
            Trace.endSection();
        }
        BenchmarkWaits.requireSatisfied(device.wait(ignored ->
                anchorsMoved(MEMO_POSITION_ID, before, direction, viewport.height()), WAIT_MS),
                "No feed progress " + direction);
    }

    private static void openDrawerTo(UiDevice device, String drawerEntryAnchor) {
        settledDrawerEntry(device, drawerEntryAnchor).click();
    }

    private static UiObject2 settledDrawerEntry(UiDevice device, String drawerEntryAnchor) {
        ensureMain(device);
        UiObject2 drawerButton = device.wait(
                Until.findObject(By.res(MAIN_DRAWER_BUTTON)), WAIT_MS);
        Objects.requireNonNull(drawerButton, "drawer button anchor missing");
        drawerButton.click();
        UiObject2 entry = device.wait(
                Until.findObject(By.res(drawerEntryAnchor)), WAIT_MS);
        Objects.requireNonNull(entry, "drawer entry anchor missing: " + drawerEntryAnchor);
        // Entries enter the semantics tree while the drawer is still sliding in; a click on
        // a mid-animation position can hit the scrim and dismiss the drawer instead.
        SystemClock.sleep(INTERACTION_SETTLE_MS);
        return entry;
    }

    /**
     * One accessibility-snapshot match: the node's resource id and bounds, resolved from a
     * fresh `UiAutomation` snapshot rather than `UiObject2` — memo lists recompose
     * continuously around inserts/deletes, so every cached-node operation (click,
     * getVisibleBounds) throws StaleObjectException.
     */
    private static final class AnchorMatch {
        final String id;
        final android.graphics.Rect bounds;

        AnchorMatch(String id, android.graphics.Rect bounds) {
            this.id = id;
            this.bounds = bounds;
        }
    }

    /**
     * First `selector` match with non-empty bounds, searching every a11y window in z-order
     * like `findObjects` — `getRootInActiveWindow` alone returns only the focused window, so
     * a lingering sheet/IME window would hide the whole app tree. An earlier ghost match
     * (an exiting card whose node still reports the anchor id with empty bounds) must not
     * shadow the visible cards behind it, so empty-bounds matches are skipped here rather
     * than treated as "no match".
     */
    private static AnchorMatch snapshotMatch(UiDevice device, Pattern selector) {
        java.util.List<AnchorMatch> matches = new java.util.ArrayList<>();
        for (android.view.accessibility.AccessibilityWindowInfo window :
                InstrumentationRegistry.getInstrumentation().getUiAutomation().getWindows()) {
            android.view.accessibility.AccessibilityNodeInfo root = window.getRoot();
            if (root != null) {
                collectResMatches(root, selector, matches);
            }
        }
        for (AnchorMatch match : matches) {
            if (!match.bounds.isEmpty()) {
                return match;
            }
        }
        return null;
    }

    private static void collectResMatches(
            android.view.accessibility.AccessibilityNodeInfo node,
            Pattern selector,
            java.util.List<AnchorMatch> out) {
        String id = node.getViewIdResourceName();
        if (id != null && selector.matcher(id).matches()) {
            android.graphics.Rect bounds = new android.graphics.Rect();
            node.getBoundsInScreen(bounds);
            out.add(new AnchorMatch(id, bounds));
        }
        for (int index = 0; index < node.getChildCount(); index++) {
            android.view.accessibility.AccessibilityNodeInfo child = node.getChild(index);
            if (child != null) {
                collectResMatches(child, selector, out);
            }
        }
    }

    /** Debug description of the raw match set for fail-closed diagnostics. */
    private static String describeMatches(UiDevice device, Pattern selector) {
        java.util.List<AnchorMatch> matches = new java.util.ArrayList<>();
        StringBuilder windows = new StringBuilder();
        int windowCount = 0;
        for (android.view.accessibility.AccessibilityWindowInfo window :
                InstrumentationRegistry.getInstrumentation().getUiAutomation().getWindows()) {
            windowCount++;
            android.view.accessibility.AccessibilityNodeInfo root = window.getRoot();
            windows.append(" {w")
                    .append(windowCount)
                    .append(" type=")
                    .append(window.getType())
                    .append(" root=")
                    .append(root == null ? "null" : String.valueOf(root.getPackageName()));
            if (root != null) {
                java.util.List<AnchorMatch> windowMatches = new java.util.ArrayList<>();
                collectResMatches(
                        root, Pattern.compile("^benchmark_.+$"), windowMatches);
                windows.append(" anchors=").append(windowMatches.size());
                collectResMatches(root, selector, matches);
            }
            windows.append('}');
        }
        StringBuilder description = new StringBuilder();
        description.append("windows=").append(windowCount).append(windows)
                .append(" matches=").append(matches.size());
        for (int index = 0; index < matches.size() && index < 4; index++) {
            AnchorMatch match = matches.get(index);
            description.append(" [")
                    .append(match.id)
                    .append(' ')
                    .append(match.bounds.toShortString())
                    .append(match.bounds.isEmpty() ? " empty" : "")
                    .append(']');
        }
        return description.toString();
    }

    private static AnchorMatch tapTarget(UiDevice device, Pattern selector) {
        // UiObject2 refreshes the node and clips its bounds to the current visible region.
        UiObject2 target = device.findObject(By.res(selector).enabled(true));
        if (target == null) return null;
        try {
            Rect bounds = target.getVisibleBounds();
            return bounds.isEmpty() ? null : new AnchorMatch(target.getResourceName(), bounds);
        } catch (StaleObjectException replaced) {
            // No gesture has been sent. Sample the replacement on the next poll.
            return null;
        }
    }

    private static AnchorMatch snapshotSettled(UiDevice device, Pattern selector) {
        AnchorMatch first = tapTarget(device, selector);
        if (first == null) {
            return null;
        }
        SystemClock.sleep(SETTLE_POLL_MS);
        AnchorMatch second = tapTarget(device, selector);
        if (second != null && second.id.equals(first.id) && second.bounds.equals(first.bounds)) {
            return second;
        }
        return null;
    }

    /** A single gesture after two matching snapshots. Only the observation can repeat. */
    private static void tapFresh(UiDevice device, Pattern selector, String label) {
        long deadline = SystemClock.uptimeMillis() + WAIT_MS;
        while (SystemClock.uptimeMillis() < deadline) {
            AnchorMatch settled = snapshotSettled(device, selector);
            if (settled != null) {
                BenchmarkWaits.requireSatisfied(
                        device.click(settled.bounds.centerX(), settled.bounds.centerY()),
                        "tap injection failed for " + label);
                return;
            }
            SystemClock.sleep(SETTLE_POLL_MS);
        }
        throw new IllegalStateException(label + " did not settle: " + describeMatches(device, selector));
    }

    private static BySelector committedCard(String marker) {
        return By.res(MEMO_CARD_ID).hasDescendant(By.textContains(marker));
    }

    private static UiObject2 requireCard(UiDevice device, String marker) {
        return Objects.requireNonNull(device.wait(Until.findObject(committedCard(marker)), SEED_DEADLINE_MS),
                "missing committed card for " + marker);
    }

    private static String cardToken(UiDevice device, String marker) {
        return requireCard(device, marker).getResourceName().substring(MEMO_CARD_PREFIX.length());
    }

    /** The newest card need not be first. Bind every operation to a unique, confirmed write. */
    private static void memoAction(UiDevice device, String marker, String... actions) {
        BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(MEMO_MENU_ROOT)), WAIT_MS),
                "a previous memo menu is still visible");
        String button = MEMO_MENU_PREFIX + cardToken(device, marker);
        tapFresh(device, Pattern.compile(Pattern.quote(button)), "menu for " + marker);
        BenchmarkWaits.requireSatisfied(device.wait(Until.hasObject(By.res(MEMO_MENU_ROOT)), WAIT_MS),
                "memo menu did not open");
        for (String action : actions) {
            tapFresh(device, Pattern.compile(Pattern.quote(action)), action);
        }
        BenchmarkWaits.requireSatisfied(device.wait(Until.gone(By.res(MEMO_MENU_ROOT)), WAIT_MS),
                "memo menu did not close after " + String.join(" / ", actions));
    }

    /** Only the injected benchmark corpus may receive this reserved, self-identifying note. */
    private static void makeWorkspaceDirty() {
        String root = arg("workspaceRoot", DEFAULT_WORKSPACE_ROOT);
        String direct = "/data/user/0/" + TARGET_PACKAGE + "/files/lomo-perf-direct";
        if (!root.equals(DEFAULT_WORKSPACE_ROOT) && !root.equals(direct)) {
            throw new IllegalArgumentException("Unrecognized benchmark workspace " + root);
        }
        String marker = "lomo-bench-dirty-" + SystemClock.elapsedRealtimeNanos();
        // Sort before the corpus so the first visible memo and new saves keep their ranks.
        String file = root + "/1998_12_28.md";
        // Reject collisions. Never glob-delete dates or grow a real memo by appending to it.
        String script = benchmarkMarkerCheck(root) + "test ! -L " + file + "; "
                + "if [ -e " + file + " ]; then grep -Eq \"^- 23:59:59 lomo-bench-dirty-[0-9]+$\" "
                + file + "; test $(wc -l < " + file + ") -eq 1; fi; "
                + "echo \"- 23:59:59 " + marker + "\" > " + file + "; "
                + "grep -Fq " + marker + " " + file;
        try {
            if (direct.equals(root)) runAsTarget(script);
            else shellText(script);
        } catch (IOException error) {
            throw new IllegalStateException("workspace dirty mutation failed", error);
        }
    }

    /** Execute a real script; a nonzero exit must fail even when the command is silent. */
    static String shellText(String command) throws IOException {
        Shell.CommandOutput output = Shell.INSTANCE.command(
                "set -e\n"
                        + "trap 'status=$?; if [ \"$status\" -ne 0 ]; then "
                        + "printf \"benchmark shell exit %s\\n\" \"$status\" >&2; fi' EXIT\n"
                        + command);
        String stdout = output.getStdOut();
        String stderr = output.getStdErr();
        if (!stderr.isBlank()) {
            throw new IOException("Benchmark setup command failed: " + command + "\n" + stderr);
        }
        return stdout;
    }

    /**
     * Scrolls the window's first scrollable down until `resId` resolves — the settings
     * category rows and the sync-center row sit below the fold of their scroll containers.
     * The scroller is re-resolved every pass so a recomposing list cannot go stale; an
     * anchor that never materializes fails closed at the wait window.
     */
    private static void scrollUntilAnchorVisible(UiDevice device, String resId) {
        long deadline = SystemClock.uptimeMillis() + WAIT_MS;
        while (device.findObject(By.res(resId)) == null) {
            UiObject2 scroller = device.findObject(By.scrollable(true));
            if (scroller != null) {
                scroller.setGestureMarginPercentage(0.1f);
                try {
                    scroller.scroll(Direction.DOWN, 0.5f);
                } catch (StaleObjectException stale) {
                    // find→scroll is not atomic: a window transition (drawer→settings
                    // sub-page) recomposes the list between the two calls and invalidates
                    // the node. Re-resolve on the next pass — the deadline still bounds it.
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) {
                break;
            }
            SystemClock.sleep(SETTLE_POLL_MS);
        }
        Objects.requireNonNull(
                device.findObject(By.res(resId)),
                "anchor " + resId + " never resolved after scrolling the page");
    }

    /**
     * Horizontal in-surface swipe: `forward` moves to the next page (content travels
     * left, right→left finger motion). Centered vertically with a 1/6 horizontal margin
     * so the gesture lands inside the surface, not on its edge gestures.
     */
    private static void swipeHorizontal(Rect bounds, int y, boolean forward) {
        int margin = Math.max(1, bounds.width() / 6);
        int fromX = forward ? bounds.right - margin : bounds.left + margin;
        int toX = forward ? bounds.left + margin : bounds.right - margin;
        BenchmarkWaits.requireSatisfied(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                .swipe(fromX, y, toX, y, 25), "horizontal swipe injection failed");
    }

    /**
     * Vertical in-surface swipe: `forward` moves to the next page (content travels up,
     * bottom→top finger motion) — the GalleryReel memo-to-memo direction.
     */
    private static void swipeVertical(UiObject2 surface, boolean forward) {
        android.graphics.Rect bounds = surface.getVisibleBounds();
        int x = bounds.centerX();
        int margin = Math.max(1, bounds.height() / 6);
        int fromY = forward ? bounds.bottom - margin : bounds.top + margin;
        int toY = forward ? bounds.top + margin : bounds.bottom - margin;
        BenchmarkWaits.requireSatisfied(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                .swipe(x, fromY, x, toY, 25), "vertical swipe injection failed");
    }

    /** Walks up the accessibility tree to the first clickable ancestor of an anchored icon. */
    private static UiObject2 clickableAncestor(UiObject2 object) {
        UiObject2 node = object;
        for (int depth = 0; depth < 6; depth++) {
            if (node.isClickable()) {
                return node;
            }
            node = node.getParent();
            Objects.requireNonNull(node, "no clickable ancestor for " + object.getResourceName());
        }
        throw new IllegalStateException(
                "no clickable ancestor within 6 levels for " + object.getResourceName());
    }

    /**
     * `compilationMode` instrumentation arg → `CompilationMode` for the startup variants.
     * Absent/`none` preserves the historical `CompilationMode.None`; `partialRequire` is
     * the fail-closed leg of the P7c release A/B — androidx `BaselineProfileMode.Require`
     * throws when no profile registered, so a measured benefit can never be fabricated by
     * an absent profile. Unknown tokens fail the test instead of guessing a mode.
     */
    private static CompilationMode compilationMode() {
        String mode = arg("compilationMode", "none");
        switch (mode) {
            case "none":
                return new CompilationMode.None();
            case "partialWarmup":
                // Amper's debug APK has no packaged baseline profile. Compile the actual
                // journey from one untimed training run and keep release A/B strict.
                return new CompilationMode.Partial(BaselineProfileMode.Disable, 1);
            case "partialRequire":
                return new CompilationMode.Partial(BaselineProfileMode.Require);
            case "full":
                return new CompilationMode.Full();
            default:
                throw new IllegalArgumentException(
                        "unknown compilationMode arg: " + mode
                                + " (expected none|partialWarmup|partialRequire|full)");
        }
    }

    static String arg(String key, String fallback) {
        Bundle arguments = InstrumentationRegistry.getArguments();
        String value = arguments.getString(key);
        return value == null ? fallback : value;
    }

    private static boolean inputMethodVisible() {
        return InstrumentationRegistry.getInstrumentation().getUiAutomation().getWindows()
                .stream().anyMatch(window -> window.getType()
                        == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD);
    }

    /** Establishes the keyboard-closed main surface before a setup action needs the FAB. */
    private static void dismissInputMethod(UiDevice device) {
        if (inputMethodVisible()
                && !Boolean.TRUE.equals(device.wait(ignored -> !inputMethodVisible(), NAV_SETTLE_MS))) {
            device.pressBack();
            BenchmarkWaits.requireSatisfied(
                    device.wait(ignored -> !inputMethodVisible(), WAIT_MS),
                    "input method remained visible after back");
        }
    }

    /**
     * Submits one uniquely marked memo through the production input sheet. A matching
     * committed card acknowledges the write; a pending card cannot satisfy the selector.
     * Missing acknowledgement fails the journey without resubmitting the mutation.
     */
    private static String createMemo(UiDevice device, String body) {
        ensureMain(device);
        dismissInputMethod(device);
        String marker = "benchmark-commit-" + UUID.randomUUID();
        UiObject2 fab = Objects.requireNonNull(device.wait(
                Until.findObject(By.res(MAIN_CREATE_FAB)), WAIT_MS), "create FAB anchor missing");
        fab.click();
        Objects.requireNonNull(device.wait(
                Until.findObject(By.res(INPUT_SHEET_ROOT)), WAIT_MS), "input sheet anchor missing");
        emptyDraftEditor(device).setText(marker + "\n" + body);
        UiObject2 submit = Objects.requireNonNull(device.wait(
                Until.findObject(By.res(INPUT_SUBMIT)), WAIT_MS), "input submit anchor missing");
        submit.click();
        BenchmarkWaits.requireSatisfied(device.wait(
                Until.gone(By.res(INPUT_SHEET_ROOT)), WAIT_MS), "input sheet stayed open after submit");
        // Pending cards have a distinct resource id. Only the Rust-confirmed committed
        // projection can acknowledge this unique submission; no snackbar or resubmit race.
        requireCard(device, marker);
        dismissInputMethod(device);
        return marker;
    }

    private static UiObject2 emptyDraftEditor(UiDevice device) {
        UiObject2 editor = Objects.requireNonNull(
                device.wait(Until.findObject(By.res(INPUT_EDITOR)), WAIT_MS), "input editor anchor missing");
        if (!android.text.TextUtils.isEmpty(editor.getText())) {
            throw new IllegalStateException("Refusing to overwrite an existing draft in the test installation");
        }
        return editor;
    }

    private static void typeIntoEditor(UiDevice device, String text) {
        waitForFocusedInput(device);
        typeText(text);
    }

    private static void waitForFocusedInput(UiDevice device) {
        BenchmarkWaits.requireSatisfied(device.wait(
                Until.hasObject(By.clazz("android.widget.EditText").focused(true)), WAIT_MS),
                "text input did not receive focus");
    }

    private static void typeText(String text) {
        typeSequence(text, LomoMacrobenchmark::typeCharacter);
    }

    private static void typeSequence(String text, Consumer<Character> send) {
        for (int index = 0; index < text.length(); index++) {
            send.accept(text.charAt(index));
            SystemClock.sleep(TYPE_INTERVAL_MS);
        }
    }

    // UiDevice.pressKeyCode waits for accessibility idle before every character. Its pauses
    // can exceed the entire draft debounce and turn one typing burst into separate saves.
    private static void typeCharacter(char character) {
        int code = keyCodeFor(character);
        UiAutomation automation = InstrumentationRegistry.getInstrumentation().getUiAutomation();
        long down = SystemClock.uptimeMillis();
        for (int action : new int[]{KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            KeyEvent event = new KeyEvent(down, SystemClock.uptimeMillis(), action, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
            if (!automation.injectInputEvent(event, true)) {
                throw new IllegalStateException("synchronous key injection was rejected");
            }
        }
    }

    private static int keyCodeFor(char c) {
        if (c >= 'a' && c <= 'z') {
            return KeyEvent.KEYCODE_A + (c - 'a');
        }
        if (c >= '0' && c <= '9') {
            return KeyEvent.KEYCODE_0 + (c - '0');
        }
        if (c == ' ') {
            return KeyEvent.KEYCODE_SPACE;
        }
        if (c == '\n') {
            return KeyEvent.KEYCODE_ENTER;
        }
        if (c == '-') {
            return KeyEvent.KEYCODE_MINUS;
        }
        if (c == '#') {
            return KeyEvent.KEYCODE_POUND;
        }
        throw new IllegalArgumentException("no keycode for '" + c + "'");
    }

    private static Intent launchIntent() {
        Intent intent = InstrumentationRegistry.getInstrumentation()
                .getContext()
                .getPackageManager()
                .getLaunchIntentForPackage(TARGET_PACKAGE);
        Objects.requireNonNull(intent, "no launcher intent for " + TARGET_PACKAGE);
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }
}
