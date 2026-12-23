package com.lomo.data.engine

import com.lomo.data.repository.StoreInvalidationBus
import java.util.concurrent.ForkJoinPool

internal fun testRustEngineAdapter(
    port: WorkspaceNativeEnginePort,
    request: NativeEngineOpenRequest? = null,
    invalidation: StoreInvalidationBus = StoreInvalidationBus(),
): RustEngineAdapter = RustEngineAdapter.acquire(
    native = port,
    platformBatchRunner =
    PlatformBatchRunner(
        native = port,
        executor =
        AndroidPlatformActionExecutor(
            access = PlatformActionAccess { error("platform action not expected") },
            currentTimeMillis = { 0L },
            readExecutor = ForkJoinPool.commonPool(),
        ),
    ),
    invalidation = invalidation,
    sessionOpenResult =
    request?.workspace?.let {
        port.openWorkspaceSession(
            host = { error("platform batch host is not expected in session tests") },
            timeZone = "UTC",
            dateFormat = requireNotNull(request.dateFormat),
            mediaStageRoot = "",
        )
    },
)
