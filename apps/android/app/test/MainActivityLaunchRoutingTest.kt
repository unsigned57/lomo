package com.lomo.app

import android.content.Intent
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.model.RecordingDeepLink
import com.lomo.domain.model.SecuritySessionState
import io.kotest.matchers.shouldBe
import io.mockk.mockk

class MainActivityLaunchRoutingTest : AppFunSpec() {
    init {
        test("extractPendingLaunchActions parses reminder action and returns OpenMemo action") {
            val intent =
                TestIntent(
                    actionValue = "com.lomo.reminder.action.OPEN",
                    stringExtras = mapOf("memo_id" to "memo-123"),
                )

            val actions = extractPendingLaunchActions(intent)

            actions shouldBe listOf(PendingLaunchAction.OpenMemo("memo-123"))
        }

        test("extractPendingLaunchActions parses reminder action with missing memo ID and returns empty list") {
            val intent = TestIntent(actionValue = "com.lomo.reminder.action.OPEN")

            val actions = extractPendingLaunchActions(intent)

            actions shouldBe emptyList()
        }

        test("extractPendingLaunchActions ignores external command actions") {
            listOf(
                "com.lomo.app.ACTION_NEW_MEMO",
                "com.lomo.app.ACTION_START_RECORDING",
                "com.lomo.app.ACTION_STOP_RECORDING",
                MainActivity.ACTION_EXTERNAL_APP_COMMAND,
            ).forEach { action ->
                val actions = extractPendingLaunchActions(TestIntent(actionValue = action))

                actions shouldBe emptyList()
            }
        }

        test("extractInitialPendingLaunchActions skips replay when restored from task history") {
            val historyIntent =
                TestIntent("com.lomo.app.ACTION_START_RECORDING")
                    .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

            val actions =
                extractInitialPendingLaunchActions(
                    activityInstanceState = ActivityInstanceState.Restored,
                    intent = historyIntent,
                )

            actions shouldBe emptyList()
        }

        test("extractPendingLaunchActions parses recording saved memo action") {
            val intent =
                TestIntent(
                    actionValue = RecordingDeepLink.ACTION_OPEN_SAVED_MEMO,
                    stringExtras = mapOf(RecordingDeepLink.EXTRA_MEMO_ID to "memo-recording"),
                )

            val actions = extractPendingLaunchActions(intent)

            actions shouldBe listOf(PendingLaunchAction.OpenMemo("memo-recording"))
        }

        test("entry flow waits for app lock resolution while preserving pending command identity") {
            val command = PendingLaunchCommand(
                id = 41L,
                action = PendingLaunchAction.SharedText("from share sheet"),
            )

            val state =
                resolvePendingLaunchCommandEntryFlowState(
                    command = command,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Resolving,
                        configuredCapabilities =
                        setOf(
                            EntryCapability.RootWorkspace,
                            EntryCapability.ImageWorkspace,
                        ),
                    ),
                )

            state shouldBe EntryFlowState.WaitingForAppLockResolution(
                request = EntryFlowRequest.PendingCommand(command),
            )
        }

        test("entry flow blocks locked pending command while preserving command identity") {
            val command = PendingLaunchCommand(
                id = 42L,
                action = PendingLaunchAction.SharedText("from share sheet"),
            )

            val state =
                resolvePendingLaunchCommandEntryFlowState(
                    command = command,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Locked,
                        configuredCapabilities =
                        setOf(
                            EntryCapability.RootWorkspace,
                            EntryCapability.ImageWorkspace,
                        ),
                    ),
                )

            state shouldBe EntryFlowState.BlockedByAppLock(
                request = EntryFlowRequest.PendingCommand(command),
            )
        }

        test("storage-failure session maps to locked entry so deep links stay queued") {
            entryAppLockStateFor(SecuritySessionState.StorageFailure) shouldBe EntryAppLockState.Locked
            entryAppLockStateFor(SecuritySessionState.Unknown) shouldBe EntryAppLockState.Resolving
            entryAppLockStateFor(SecuritySessionState.LockOff) shouldBe EntryAppLockState.Unlocked
            entryAppLockStateFor(SecuritySessionState.Unlocked) shouldBe EntryAppLockState.Unlocked
        }

        test("entry flow keeps default launch blocked without synthesizing a pending command") {
            val state =
                resolveEntryFlowState(
                    request = EntryFlowRequest.DefaultLaunch,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Locked,
                        configuredCapabilities = setOf(EntryCapability.RootWorkspace),
                    ),
                )

            state shouldBe EntryFlowState.BlockedByAppLock(request = EntryFlowRequest.DefaultLaunch)
        }

        test("entry flow blocks locked external command while preserving original shared text") {
            val action = PendingLaunchAction.SharedText("from share sheet")
            val command = PendingLaunchCommand(id = 49L, action = action)

            val state =
                resolveEntryFlowState(
                    request = EntryFlowRequest.PendingCommand(command),
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Locked,
                        configuredCapabilities =
                        setOf(
                            EntryCapability.RootWorkspace,
                            EntryCapability.ImageWorkspace,
                        ),
                    ),
                )

            state shouldBe EntryFlowState.BlockedByAppLock(
                request = EntryFlowRequest.PendingCommand(command),
            )
        }

        test("entry flow waits for configured workspace readiness while preserving pending command identity") {
            val command = PendingLaunchCommand(
                id = 43L,
                action = PendingLaunchAction.OpenMemo("memo-from-reminder"),
            )

            val state =
                resolvePendingLaunchCommandEntryFlowState(
                    command = command,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Unlocked,
                        workspace = EntryWorkspaceState.Preparing,
                        configuredCapabilities = setOf(EntryCapability.RootWorkspace),
                    ),
                )

            state shouldBe EntryFlowState.WaitingForWorkspaceReadiness(
                request = EntryFlowRequest.PendingCommand(command),
            )
        }

        test("entry flow keeps widget open command recoverable when root workspace is not configured") {
            val command = PendingLaunchCommand(
                id = 44L,
                action = PendingLaunchAction.OpenMemo("memo-widget"),
            )

            val state =
                resolvePendingLaunchCommandEntryFlowState(
                    command = command,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Unlocked,
                        configuredCapabilities = emptySet(),
                    ),
                )

            state shouldBe
                EntryFlowState.NeedsWorkspaceSetup(
                    request = EntryFlowRequest.PendingCommand(command),
                    missingCapabilities = setOf(EntryCapability.RootWorkspace),
                )
        }

        test("entry flow keeps share image command recoverable when image workspace is missing") {
            val command = PendingLaunchCommand(
                id = 45L,
                action = PendingLaunchAction.SharedImage(mockk()),
            )

            val state =
                resolvePendingLaunchCommandEntryFlowState(
                    command = command,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Unlocked,
                        configuredCapabilities = setOf(EntryCapability.RootWorkspace),
                    ),
                )

            state shouldBe
                EntryFlowState.MissingRequiredCapability(
                    request = EntryFlowRequest.PendingCommand(command),
                    missingCapabilities = setOf(EntryCapability.ImageWorkspace),
                )
        }

        test("entry flow maps ready pending commands without dropping payloads or command identity") {
            val sharedText = PendingLaunchCommand(
                id = 46L,
                action = PendingLaunchAction.SharedText("note body"),
            )
            val openMemo = PendingLaunchCommand(
                id = 47L,
                action = PendingLaunchAction.OpenMemo("memo-42"),
            )
            val readiness =
                EntryFlowReadiness(
                    appLock = EntryAppLockState.Unlocked,
                    configuredCapabilities =
                    setOf(
                        EntryCapability.RootWorkspace,
                        EntryCapability.ImageWorkspace,
                    ),
                )

            resolvePendingLaunchCommandEntryFlowState(
                command = sharedText,
                readiness = readiness,
            ) shouldBe EntryFlowState.Ready(sharedText)

            resolvePendingLaunchCommandEntryFlowState(
                command = openMemo,
                readiness = readiness,
            ) shouldBe EntryFlowState.Ready(openMemo)
        }

        test("entry flow resolves normal launch as ready default surface when readiness is complete") {
            val state =
                resolveEntryFlowState(
                    request = EntryFlowRequest.DefaultLaunch,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Unlocked,
                        configuredCapabilities = setOf(EntryCapability.RootWorkspace),
                    ),
                )

            state shouldBe EntryFlowState.ReadyForDefaultLaunch
        }

        test("entry flow routes engine read-only recovery before writable surfaces") {
            val command = PendingLaunchCommand(
                id = 48L,
                action = PendingLaunchAction.OpenMemo("memo-recovery"),
            )

            val state =
                resolvePendingLaunchCommandEntryFlowState(
                    command = command,
                    readiness =
                    EntryFlowReadiness(
                        appLock = EntryAppLockState.Unlocked,
                        workspace = EntryWorkspaceState.ReadOnlyRecovery,
                        configuredCapabilities = setOf(EntryCapability.RootWorkspace),
                        recoveryCode = "journal_corrupt",
                        recoveryDiagnostic = "checksum mismatch",
                    ),
                )

            state shouldBe
                EntryFlowState.EngineReadOnlyRecovery(
                    request = EntryFlowRequest.PendingCommand(command),
                    code = "journal_corrupt",
                    diagnostic = "checksum mismatch",
                )
        }

        test("entryWorkspaceStateFor maps the published mount into the entry workspace lane") {
            entryWorkspaceStateFor(
                com.lomo.domain.model.WorkspaceMount(
                    readiness = com.lomo.domain.model.EngineReadiness.AwaitingWorkspaceSelection,
                    location = null,
                    authority = null,
                    freshness = com.lomo.domain.model.ProjectionFreshness.Unavailable,
                ),
            ).first shouldBe EntryWorkspaceState.Resolving
            entryWorkspaceStateFor(
                com.lomo.domain.model.WorkspaceMount(
                    readiness = com.lomo.domain.model.EngineReadiness.Opening,
                    location = null,
                    authority = null,
                    freshness = com.lomo.domain.model.ProjectionFreshness.Unavailable,
                ),
            ).first shouldBe EntryWorkspaceState.Preparing
            entryWorkspaceStateFor(
                com.lomo.domain.model.WorkspaceMount(
                    readiness = com.lomo.domain.model.EngineReadiness.Ready,
                    location = com.lomo.domain.model.StorageLocation("/workspace"),
                    authority =
                    com.lomo.domain.model.WorkspaceAuthority(
                        workspaceId = "w",
                        generation = 1,
                        projectionRevision = 1uL,
                    ),
                    freshness = com.lomo.domain.model.ProjectionFreshness.Verified(1uL),
                ),
            ).first shouldBe EntryWorkspaceState.Ready
            val recovery =
                entryWorkspaceStateFor(
                    com.lomo.domain.model.WorkspaceMount(
                        readiness =
                        com.lomo.domain.model.EngineReadiness.ReadOnlyRecovery(
                            category = com.lomo.domain.model.EngineFailureCategory.CORRUPTION,
                            code = "journal_corrupt",
                            retryDisposition = com.lomo.domain.model.EngineRetryDisposition.NEVER,
                            diagnostic = "checksum mismatch",
                        ),
                        location = null,
                        authority = null,
                        freshness = com.lomo.domain.model.ProjectionFreshness.Unavailable,
                    ),
                )
            recovery.first shouldBe EntryWorkspaceState.ReadOnlyRecovery
            recovery.second shouldBe ("journal_corrupt" to "checksum mismatch")
        }

        test("entryWorkspaceStateFor keeps dispatch waiting while a Ready mount does not admit reads") {
            listOf(
                com.lomo.domain.model.WorkspaceMount(
                    readiness = com.lomo.domain.model.EngineReadiness.Ready,
                    location = com.lomo.domain.model.StorageLocation("/workspace"),
                    authority = null,
                    freshness = com.lomo.domain.model.ProjectionFreshness.Unavailable,
                ),
                com.lomo.domain.model.WorkspaceMount(
                    readiness = com.lomo.domain.model.EngineReadiness.Ready,
                    location = com.lomo.domain.model.StorageLocation("/workspace"),
                    authority =
                    com.lomo.domain.model.WorkspaceAuthority(
                        workspaceId = "w",
                        generation = 1,
                        projectionRevision = 2uL,
                    ),
                    freshness = com.lomo.domain.model.ProjectionFreshness.Unavailable,
                ),
            ).forEach { mount ->
                entryWorkspaceStateFor(mount).first shouldBe EntryWorkspaceState.Preparing
            }
        }

        test("dispatchPendingLaunchCommand hands only ready commands to their consumer") {
            val readiness =
                EntryFlowReadiness(
                    appLock = EntryAppLockState.Unlocked,
                    configuredCapabilities = EntryCapability.entries.toSet(),
                    workspace = EntryWorkspaceState.Ready,
                )
            val dispatched = mutableListOf<PendingLaunchAction>()

            val ready =
                dispatchPendingLaunchCommand(
                    command = PendingLaunchCommand(id = 7L, action = PendingLaunchAction.OpenMemo("m-1")),
                    readiness = readiness,
                ) { action -> dispatched += action }

            ready shouldBe true
            dispatched shouldBe listOf(PendingLaunchAction.OpenMemo("m-1"))

            val pending = PendingLaunchCommand(id = 8L, action = PendingLaunchAction.SharedText("x"))
            val waiting = listOf(
                readiness.copy(appLock = EntryAppLockState.Locked),
                readiness.copy(workspace = EntryWorkspaceState.Resolving),
                readiness.copy(workspace = EntryWorkspaceState.Preparing),
                readiness.copy(workspace = EntryWorkspaceState.ReadOnlyRecovery),
            )
            for (state in waiting) {
                dispatchPendingLaunchCommand(pending, state) { dispatched += it } shouldBe false
            }
            dispatched shouldBe listOf(PendingLaunchAction.OpenMemo("m-1"))
        }

        test("a cold-restored pending command queue keeps ids and payloads so dispatch runs once") {
            val imageUri = mockk<android.net.Uri>()
            io.mockk.every { imageUri.toString() } returns "content://img/1"
            io.mockk.mockkStatic(android.net.Uri::class)
            io.mockk.every { android.net.Uri.parse("content://img/1") } returns imageUri
            try {
                val commands =
                    listOf(
                        PendingLaunchCommand(id = 3L, action = PendingLaunchAction.SharedText("hello")),
                        PendingLaunchCommand(id = 4L, action = PendingLaunchAction.SharedImage(imageUri)),
                        PendingLaunchCommand(id = 5L, action = PendingLaunchAction.OpenMemo("m-9")),
                        PendingLaunchCommand(
                            id = 6L,
                            action = PendingLaunchAction.OpenDestination(WidgetDestination.STATISTICS),
                        ),
                    )

                val snapshot = pendingLaunchCommandsSnapshot(nextCommandId = 7L, commands = commands)
                val (nextId, restored) = snapshot.toPendingLaunchQueue()

                nextId shouldBe 7L
                restored shouldBe commands
            } finally {
                io.mockk.unmockkStatic(android.net.Uri::class)
            }
        }

        test("extractPendingLaunchActions parses widget destination actions cleanly") {
            WidgetDestination.entries.forEach { destination ->
                val intent =
                    TestIntent(
                        actionValue = MainActivity.ACTION_OPEN_DESTINATION,
                        stringExtras = mapOf(MainActivity.EXTRA_WIDGET_DESTINATION to destination.name),
                    )

                extractPendingLaunchActions(intent) shouldBe
                    listOf(PendingLaunchAction.OpenDestination(destination))
            }

            val invalid =
                TestIntent(
                    actionValue = MainActivity.ACTION_OPEN_DESTINATION,
                    stringExtras = mapOf(MainActivity.EXTRA_WIDGET_DESTINATION to "UNKNOWN_DEST"),
                )
            extractPendingLaunchActions(invalid) shouldBe emptyList()
        }

        test("entry flow gates widget destination behind app lock and root workspace") {
            val command =
                PendingLaunchCommand(
                    id = 88L,
                    action = PendingLaunchAction.OpenDestination(WidgetDestination.DAILY_REVIEW),
                )

            resolvePendingLaunchCommandEntryFlowState(
                command = command,
                readiness =
                EntryFlowReadiness(
                    appLock = EntryAppLockState.Locked,
                    configuredCapabilities = setOf(EntryCapability.RootWorkspace),
                    workspace = EntryWorkspaceState.Ready,
                ),
            ) shouldBe EntryFlowState.BlockedByAppLock(EntryFlowRequest.PendingCommand(command))

            resolvePendingLaunchCommandEntryFlowState(
                command = command,
                readiness =
                EntryFlowReadiness(
                    appLock = EntryAppLockState.Unlocked,
                    configuredCapabilities = setOf(EntryCapability.RootWorkspace),
                    workspace = EntryWorkspaceState.Ready,
                ),
            ) shouldBe EntryFlowState.Ready(command = command)
        }

        test("extractPendingLaunchActions parses process text intent with plain string extra") {
            val intent =
                TestIntent(
                    actionValue = Intent.ACTION_PROCESS_TEXT,
                    typeValue = "text/plain",
                    stringExtras = mapOf(Intent.EXTRA_PROCESS_TEXT to "selected phrase"),
                )

            extractPendingLaunchActions(intent) shouldBe
                listOf(PendingLaunchAction.SharedText("selected phrase"))
        }

        test("extractPendingLaunchActions parses process text intent with styled CharSequence extra") {
            val intent =
                TestIntent(
                    actionValue = Intent.ACTION_PROCESS_TEXT,
                    typeValue = "text/plain",
                    charSequenceExtras = mapOf(Intent.EXTRA_PROCESS_TEXT to StringBuilder("selected quote")),
                )

            extractPendingLaunchActions(intent) shouldBe
                listOf(PendingLaunchAction.SharedText("selected quote"))
        }

        test("extractPendingLaunchActions ignores process text intent with missing or blank extra") {
            listOf(
                TestIntent(actionValue = Intent.ACTION_PROCESS_TEXT, typeValue = "text/plain"),
                TestIntent(
                    actionValue = Intent.ACTION_PROCESS_TEXT,
                    typeValue = "text/plain",
                    charSequenceExtras = mapOf(Intent.EXTRA_PROCESS_TEXT to ""),
                ),
                TestIntent(
                    actionValue = Intent.ACTION_PROCESS_TEXT,
                    typeValue = "text/plain",
                    charSequenceExtras = mapOf(Intent.EXTRA_PROCESS_TEXT to "   \n\t  "),
                ),
            ).forEach { intent ->
                extractPendingLaunchActions(intent) shouldBe emptyList()
            }
        }

        test("extractPendingLaunchActions ignores process text intent with non-text MIME type") {
            val intent =
                TestIntent(
                    actionValue = Intent.ACTION_PROCESS_TEXT,
                    typeValue = "image/png",
                    charSequenceExtras = mapOf(Intent.EXTRA_PROCESS_TEXT to "ignored"),
                )

            extractPendingLaunchActions(intent) shouldBe emptyList()
        }

        test("extractPendingLaunchActions and fresh initial extraction ignore history-replayed intents") {
            val processTextHistoryIntent =
                TestIntent(
                    actionValue = Intent.ACTION_PROCESS_TEXT,
                    typeValue = "text/plain",
                    charSequenceExtras = mapOf(Intent.EXTRA_PROCESS_TEXT to "stale selection"),
                ).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
            val sendHistoryIntent =
                TestIntent(
                    actionValue = Intent.ACTION_SEND,
                    typeValue = "text/plain",
                    stringExtras = mapOf(Intent.EXTRA_TEXT to "stale share"),
                ).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

            listOf(processTextHistoryIntent, sendHistoryIntent).forEach { historyIntent ->
                extractPendingLaunchActions(historyIntent) shouldBe emptyList()
                extractInitialPendingLaunchActions(
                    activityInstanceState = ActivityInstanceState.Fresh,
                    intent = historyIntent,
                ) shouldBe emptyList()
            }
        }
    }
}

private class TestIntent(
    private val actionValue: String,
    private val stringExtras: Map<String, String> = emptyMap(),
    private val typeValue: String? = null,
    private val charSequenceExtras: Map<String, CharSequence> = emptyMap(),
) : Intent() {
    private val mutableStringExtras = stringExtras.toMutableMap()
    private var mutableFlags: Int = 0

    override fun getAction(): String = actionValue

    override fun getType(): String? = typeValue

    override fun getFlags(): Int = mutableFlags

    override fun addFlags(flags: Int): Intent {
        mutableFlags = mutableFlags or flags
        return this
    }

    override fun getStringExtra(name: String): String? = mutableStringExtras[name]

    override fun getCharSequenceExtra(name: String): CharSequence? =
        charSequenceExtras[name] ?: mutableStringExtras[name]

    override fun putExtra(name: String, value: String?): Intent {
        if (value == null) {
            mutableStringExtras.remove(name)
        } else {
            mutableStringExtras[name] = value
        }
        return this
    }
}
