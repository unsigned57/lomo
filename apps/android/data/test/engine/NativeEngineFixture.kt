package com.lomo.data.engine

import com.lomo.data.repository.StoreInvalidationBus
import java.util.concurrent.ForkJoinPool

internal fun testRustEngineAdapter(
    port: WorkspaceNativeEnginePort,
    request: NativeEngineOpenRequest? = null,
    invalidation: StoreInvalidationBus = StoreInvalidationBus(),
): RustEngineAdapter {
    val executor =
        AndroidPlatformActionExecutor(
            access = PlatformActionAccess { error("platform action not expected") },
            currentTimeMillis = { 0L },
            readExecutor = ForkJoinPool.commonPool(),
        )
    return RustEngineAdapter.acquire(
        native = port,
        platformBatchRunner = PlatformBatchRunner(native = port, executor = executor),
        invalidation = invalidation,
        sessionOpenResult = request?.workspace?.let {
            port.openWorkspaceSession(
                host = BoltFfiNativeEngineFactory.SessionPlatformBatchHost(executor),
                timeZone = "UTC",
                dateFormat = requireNotNull(request.dateFormat),
                mediaStageRoot = "",
            )
        },
    )
}
