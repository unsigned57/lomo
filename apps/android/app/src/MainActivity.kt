package com.lomo.app

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.app.feature.main.MainViewModel
import com.lomo.app.feature.preferences.AppPreferencesState
import com.lomo.app.media.VideoPlaybackSession
import com.lomo.app.util.activityKoinViewModel
import com.lomo.app.util.injectedKoinViewModel
import com.lomo.domain.model.ColorSource
import com.lomo.domain.model.ContrastLevel
import com.lomo.domain.model.SecuritySessionState
import com.lomo.domain.model.obscuresRecents
import com.lomo.domain.repository.LanShareService
import com.lomo.domain.repository.SecuritySessionController
import com.lomo.domain.repository.SecuritySessionPolicy
import com.lomo.ui.benchmark.BenchmarkAnchorConfig
import com.lomo.ui.benchmark.LocalBenchmarkAnchorConfig
import com.lomo.ui.media.AudioPlayerController
import com.lomo.ui.media.LocalAudioPlayerManager
import com.lomo.ui.theme.LomoTheme
import com.lomo.ui.theme.TypographyScales
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private val audioPlayerController: AudioPlayerController by inject()
    private val shareServiceManager: LanShareService by inject()
    private val securitySessionController: SecuritySessionController by inject()
    private val securitySessionPolicy: SecuritySessionPolicy by inject()
    private val trustedLaunchIntents: TrustedLaunchIntents by inject()
    private val externalAppCommandStore: ExternalAppCommandStore by inject()
    private val appStartupCoordinator: com.lomo.app.startup.AppStartupCoordinator by inject()

    private val viewModel: MainViewModel by viewModel()
    private var currentUiMode by mutableIntStateOf(Configuration.UI_MODE_NIGHT_UNDEFINED)
    private val pendingLaunchCommandQueue = PendingLaunchCommandQueue()
    private val shareServicesStarted = AtomicBoolean(false)

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_LAUNCH_COMMANDS, pendingLaunchCommandQueue.snapshotJson())
    }

    private fun restorePendingLaunchCommands(savedInstanceState: Bundle?) {
        pendingLaunchCommandQueue.restore(
            savedInstanceState?.getString(KEY_PENDING_LAUNCH_COMMANDS),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        currentUiMode = resources.configuration.uiMode

        splashScreen.setKeepOnScreenCondition(::shouldKeepSplashScreenVisible)
        enableEdgeToEdge()
        // The Activity is the explicit engine start requester: Application.onCreate never opens
        // native, and tile/widget wakes resolve without mounting the workspace.
        viewModel.requestEngineStart()
        restorePendingLaunchCommands(savedInstanceState)
        handleInitialIntent(
            intent = intent,
            savedInstanceState = savedInstanceState,
        )
        setMainContent()
        // A real draw admits deferred work even when the first surface is the lock screen.
        // Remove the listener after traversal: removing it inside onDraw is forbidden by Android.
        val decorView = window.decorView
        val observer = decorView.viewTreeObserver
        observer.addOnDrawListener(object : android.view.ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                decorView.post {
                    if (observer.isAlive) observer.removeOnDrawListener(this)
                    appStartupCoordinator.onFirstFrameDrawn()
                }
            }
        })
        // Network service bootstrap is not required for first frame rendering.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                appStartupCoordinator.awaitFirstFrame()
                if (shareServicesStarted.compareAndSet(false, true)) {
                    shareServiceManager.startServices()
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        currentUiMode = resources.configuration.uiMode
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        currentUiMode = newConfig.uiMode
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        consumeTrustedLaunchExtraction(
            trustedLaunchIntents.extractTrustedExternalAppCommand(intent),
            externalAppCommandStore::enqueue,
        )
        extractPendingLaunchActions(intent = intent).forEach(pendingLaunchCommandQueue::enqueue)
    }

    private fun handleInitialIntent(intent: Intent?, savedInstanceState: Bundle?) {
        val activityInstanceState =
            if (savedInstanceState == null) {
                ActivityInstanceState.Fresh
            } else {
                ActivityInstanceState.Restored
            }
        if (shouldProcessInitialLaunchIntent(activityInstanceState = activityInstanceState)) {
            consumeTrustedLaunchExtraction(
                trustedLaunchIntents.extractTrustedExternalAppCommand(intent),
                externalAppCommandStore::enqueue,
            )
        }
        extractInitialPendingLaunchActions(
            activityInstanceState = activityInstanceState,
            intent = intent,
        ).forEach(pendingLaunchCommandQueue::enqueue)
    }

    override fun onDestroy() {
        super.onDestroy()
        shareServiceManager.stopServices()
    }

    private fun shouldKeepSplashScreenVisible(): Boolean = shouldKeepMainSplashVisible(
        session = securitySessionPolicy.observe().value,
    )

    private fun setMainContent() {
        setContent {
            MainActivityScreen(
                audioPlayerController = audioPlayerController,
                shareServiceManager = shareServiceManager,
                currentUiMode = currentUiMode,
                onRequestUnlock = { onSuccess, onFailure ->
                    requestAppUnlock(
                        activity = this@MainActivity,
                        onSuccess = onSuccess,
                        onFailure = onFailure,
                    )
                },
                onAuthenticated = securitySessionController::recordAuthenticated,
                onRefreshSession = {
                    lifecycleScope.launch {
                        securitySessionController.refresh()
                    }
                },
                securitySessionPolicy = securitySessionPolicy,
                pendingLaunchCommands = pendingLaunchCommandQueue.commands,
                onPendingLaunchCommandConsumed = pendingLaunchCommandQueue::consume,
            )
        }
    }

    companion object {
        const val ACTION_EXTERNAL_APP_COMMAND = "com.lomo.app.ACTION_EXTERNAL_APP_COMMAND"
        const val ACTION_OPEN_MEMO = "com.lomo.app.ACTION_OPEN_MEMO"
        const val ACTION_OPEN_DESTINATION = "com.lomo.app.ACTION_OPEN_DESTINATION"
        const val EXTRA_WIDGET_DESTINATION = "com.lomo.app.extra.WIDGET_DESTINATION"
        private const val KEY_PENDING_LAUNCH_COMMANDS = "lomo.pendingLaunchCommands"
    }
}

private data class RootPreferences(
    val themeMode: String,
    val colorSource: ColorSource,
    val contrastLevel: ContrastLevel,
    val pureBlackDark: Boolean,
    val customFontFamily: FontFamily,
    val typography: TypographyScales,
    val hapticFeedbackEnabled: Boolean,
    val isHydrated: Boolean,
)

private fun AppPreferencesState.rootPreferences() = RootPreferences(
    themeMode = themeMode.value,
    colorSource = colorSource,
    contrastLevel = contrastLevel,
    pureBlackDark = pureBlackDark,
    customFontFamily = customFontFamily,
    typography = TypographyScales(
        fontSizeScale = typographyFontSizeScale,
        lineHeightScale = typographyLineHeightScale,
        letterSpacingScale = typographyLetterSpacingScale,
        paragraphSpacingScale = typographyParagraphSpacingScale,
    ),
    hapticFeedbackEnabled = hapticFeedbackEnabled,
    isHydrated = isHydrated,
)

@Composable
private fun MainActivityScreen(
    audioPlayerController: AudioPlayerController,
    shareServiceManager: LanShareService,
    currentUiMode: Int,
    onRequestUnlock: (onSuccess: () -> Unit, onFailure: (String) -> Unit) -> Unit,
    onAuthenticated: () -> Unit,
    onRefreshSession: () -> Unit,
    securitySessionPolicy: SecuritySessionPolicy,
    pendingLaunchCommands: ImmutableList<PendingLaunchCommand>,
    onPendingLaunchCommandConsumed: (Long) -> Unit,
    viewModel: MainViewModel = injectedKoinViewModel(),
) {
    val preferences = viewModel.appPreferences.collectAsStateWithLifecycle()
    val appPreferences by remember(preferences) { derivedStateOf { preferences.value.rootPreferences() } }
    val session by securitySessionPolicy.observe().collectAsStateWithLifecycle()
    val appLockUiState =
        rememberAppLockUiState(
            session = session,
            onRequestUnlock = onRequestUnlock,
            onAuthenticated = onAuthenticated,
            onRefreshSession = onRefreshSession,
        )
    var nextLaunchNavigationId by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableLongStateOf(0L)
    }
    var pendingLaunchNavigation by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<PendingLaunchNavigationRequest?>(null)
    }
    ApplyRecentsObscure(obscure = session.obscuresRecents())

    WithActivityForegroundEntry { foregroundEntryIdState ->
        MainActivityRoot(
            appPreferences = appPreferences,
            session = session,
            appLockUiState = appLockUiState,
            foregroundEntryIdState = foregroundEntryIdState,
            pendingLaunchCommands = pendingLaunchCommands,
            onPendingLaunchCommandConsumed = onPendingLaunchCommandConsumed,
            pendingLaunchNavigation = pendingLaunchNavigation,
            onRequestLaunchNavigation = { target ->
                nextLaunchNavigationId += 1L
                pendingLaunchNavigation = PendingLaunchNavigationRequest(nextLaunchNavigationId, target)
            },
            onConsumeLaunchNavigation = { requestId ->
                if (pendingLaunchNavigation?.id == requestId) {
                    pendingLaunchNavigation = null
                }
            },
            audioPlayerController = audioPlayerController,
            shareServiceManager = shareServiceManager,
            currentUiMode = currentUiMode,
        )
    }
}

internal val LocalCameraReturn = androidx.compose.runtime.staticCompositionLocalOf<() -> Unit> {
    error("Camera capture requires a foreground activity host")
}

@Composable
private fun WithActivityForegroundEntry(content: @Composable (androidx.compose.runtime.State<Long>) -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycle = lifecycleOwner.lifecycle
    val initialState = remember(lifecycleOwner) { ForegroundEntryPolicy.initialState(lifecycle.currentState) }
    var foregroundEntryState = remember(lifecycleOwner) { initialState }
    val entryIdState = remember(lifecycleOwner) {
        androidx.compose.runtime.mutableLongStateOf(initialState.entryId)
    }

    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                foregroundEntryState =
                    ForegroundEntryPolicy.applyLifecycleEvent(
                        state = foregroundEntryState,
                        event = event,
                    )
                entryIdState.longValue = foregroundEntryState.entryId
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val onCameraReturn: () -> Unit = remember(lifecycleOwner) {
        {
            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                foregroundEntryState = ForegroundEntryPolicy.cameraResult(foregroundEntryState)
                entryIdState.longValue = foregroundEntryState.entryId
            }
        }
    }
    CompositionLocalProvider(LocalCameraReturn provides onCameraReturn) {
        content(entryIdState)
    }
}

@Composable
private fun MainActivityRoot(
    appPreferences: RootPreferences,
    session: SecuritySessionState,
    appLockUiState: AppLockUiState,
    foregroundEntryIdState: androidx.compose.runtime.State<Long>,
    pendingLaunchCommands: ImmutableList<PendingLaunchCommand>,
    onPendingLaunchCommandConsumed: (Long) -> Unit,
    pendingLaunchNavigation: PendingLaunchNavigationRequest?,
    onRequestLaunchNavigation: (LaunchNavigationTarget) -> Unit,
    onConsumeLaunchNavigation: (Long) -> Unit,
    audioPlayerController: AudioPlayerController,
    shareServiceManager: LanShareService,
    currentUiMode: Int,
) {
    val storageFailureMessage =
        if (session is SecuritySessionState.StorageFailure) {
            stringResource(R.string.app_lock_error_preference_unreadable)
        } else {
            null
        }
    LomoTheme(
        themeMode = appPreferences.themeMode,
        colorSource = appPreferences.colorSource,
        contrastLevel = appPreferences.contrastLevel,
        pureBlackDark = appPreferences.pureBlackDark,
        fontFamily = appPreferences.customFontFamily,
        typographyScales = appPreferences.typography,
        currentUiMode = currentUiMode,
        isPreferencesHydrated = appPreferences.isHydrated,
    ) {
        com.lomo.ui.util.ProvideAppHapticFeedback(enabled = appPreferences.hapticFeedbackEnabled) {
            DispatchPendingLaunchCommands(
                session = session,
                pendingLaunchCommands = pendingLaunchCommands,
                onPendingLaunchCommandConsumed = onPendingLaunchCommandConsumed,
                onRequestLaunchNavigation = onRequestLaunchNavigation,
            )
            val motionScheme = com.lomo.ui.theme.LocalLomoMotion.current.layout
            AnimatedContent(
                targetState = appLockUiState.isGateVisible,
                label = "AppLockGateTransition",
                transitionSpec = {
                    androidx.compose.animation.fadeIn(motionScheme.defaultEffectsSpec()) togetherWith
                        androidx.compose.animation.fadeOut(motionScheme.fastEffectsSpec())
                },
            ) { isLockGateVisible ->
                if (isLockGateVisible) {
                    AppLockGate(
                        isConfigLoading = appLockUiState.isConfigLoading,
                        isUnlockInProgress = appLockUiState.isUnlockInProgress,
                        errorMessage = storageFailureMessage ?: appLockUiState.errorMessage,
                        onRetry = {
                            if (!appLockUiState.isUnlockInProgress && !appLockUiState.isConfigLoading) {
                                appLockUiState.requestUnlock()
                            }
                        },
                    )
                } else {
                    UnlockedAppRoot(
                        foregroundEntryIdState = foregroundEntryIdState,
                        pendingLaunchCommands = pendingLaunchCommands,
                        pendingLaunchNavigation = pendingLaunchNavigation,
                        onConsumeLaunchNavigation = onConsumeLaunchNavigation,
                        audioPlayerController = audioPlayerController,
                        shareServiceManager = shareServiceManager,
                    )
                }
            }
        }
    }
}

@Composable
private fun UnlockedAppRoot(
    foregroundEntryIdState: androidx.compose.runtime.State<Long>,
    pendingLaunchCommands: ImmutableList<PendingLaunchCommand>,
    pendingLaunchNavigation: PendingLaunchNavigationRequest?,
    onConsumeLaunchNavigation: (Long) -> Unit,
    audioPlayerController: AudioPlayerController,
    shareServiceManager: LanShareService,
) {
    val context = LocalContext.current
    val videoPlaybackSession = org.koin.compose.koinInject<VideoPlaybackSession>()
    val workspace = org.koin.compose.koinInject<com.lomo.domain.usecase.ObserveWorkspaceSessionUseCase>()
    val mount by workspace.mount.collectAsStateWithLifecycle()
    DisposableEffect(videoPlaybackSession, mount.authority?.generation, mount.attachments) {
        onDispose { videoPlaybackSession.release() }
    }
    androidx.lifecycle.compose.LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        videoPlaybackSession.pause()
    }
    CompositionLocalProvider(
        LocalAudioPlayerManager provides audioPlayerController,
        LocalBenchmarkAnchorConfig provides
            BenchmarkAnchorConfig(
                enabled = AppBuildInfo.benchmarkAnchorsEnabled(context),
                pinnedBadge = BenchmarkAnchorContract.MEMO_PINNED_BADGE,
                taskRow = BenchmarkAnchorContract.TASK_ROW,
                taskCheckbox = BenchmarkAnchorContract.TASK_CHECKBOX,
            ),
    ) {
        LomoAppRoot(
            shareServiceManager = shareServiceManager,
            foregroundEntryIdState = foregroundEntryIdState,
            suppressForegroundAutoInput =
            pendingLaunchCommands.isNotEmpty() || pendingLaunchNavigation != null,
            pendingLaunchNavigation = pendingLaunchNavigation,
            onConsumeLaunchNavigation = onConsumeLaunchNavigation,
        )
    }
}

@Composable
private fun DispatchPendingLaunchCommands(
    session: SecuritySessionState,
    pendingLaunchCommands: ImmutableList<PendingLaunchCommand>,
    onPendingLaunchCommandConsumed: (Long) -> Unit,
    onRequestLaunchNavigation: (LaunchNavigationTarget) -> Unit,
    viewModel: MainViewModel = activityKoinViewModel(),
) {
    if (pendingLaunchCommands.isEmpty()) {
        return
    }
    val mount by viewModel.mount.collectAsStateWithLifecycle()
    val (workspaceState, _) = entryWorkspaceStateFor(mount)
    val appLock = entryAppLockStateFor(session)
    // Dispatch binds the security session, the mount epoch and the command id: an epoch change
    // re-resolves every remaining command against the new workspace, and each command is
    // acknowledged immediately after its own dispatch so a cancelled pass never re-fires it.
    val mountEpoch = mount.location?.raw
    LaunchedEffect(pendingLaunchCommands, workspaceState, appLock, mountEpoch) {
        val readiness =
            EntryFlowReadiness(
                appLock = appLock,
                configuredCapabilities = EntryCapability.entries.toSet(),
                workspace = workspaceState,
            )
        pendingLaunchCommands.forEach { command ->
            val dispatched =
                dispatchPendingLaunchCommand(
                    command = command,
                    readiness = readiness,
                ) { action ->
                    when (action) {
                        is PendingLaunchAction.SharedText -> {
                            viewModel.handleSharedText(action.text)
                            onRequestLaunchNavigation(LaunchNavigationTarget.Main)
                        }

                        is PendingLaunchAction.SharedImage -> {
                            viewModel.handleSharedImage(action.uri)
                            onRequestLaunchNavigation(LaunchNavigationTarget.Main)
                        }

                        is PendingLaunchAction.OpenMemo -> {
                            viewModel.requestOpenMemo(action.memoId)
                            onRequestLaunchNavigation(LaunchNavigationTarget.Main)
                        }

                        is PendingLaunchAction.OpenDestination ->
                            onRequestLaunchNavigation(LaunchNavigationTarget.Widget(action.destination))
                    }
                }
            if (dispatched) {
                onPendingLaunchCommandConsumed(command.id)
            }
        }
    }
}
