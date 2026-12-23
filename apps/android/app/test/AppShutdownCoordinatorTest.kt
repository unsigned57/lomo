package com.lomo.app

import android.content.ComponentCallbacks2
import com.lomo.app.testing.AppFunSpec
import com.lomo.domain.repository.AppBackgroundWorkRepository
import com.lomo.domain.repository.AppUpdateTransportLifecycleRepository
import com.lomo.domain.repository.MemoryCacheTrimRepository
import io.kotest.matchers.shouldBe

class AppShutdownCoordinatorTest : AppFunSpec() {
    init {
        test("given app shutdown when resources close then update transport lifecycle is closed once") {
            val transportLifecycle = FakeAppUpdateTransportLifecycleRepository()
            val backgroundWork = FakeAppBackgroundWorkRepository()
            val coordinator =
                AppShutdownCoordinator(transportLifecycle, backgroundWork, FakeMemoryCacheTrimRepository())

            coordinator.closeAppResources()

            transportLifecycle.closeCount shouldBe 1
            backgroundWork.cancelCount shouldBe 1
        }

        test(
            "given ui hidden trim memory when app lifecycle is handled then update transport lifecycle is closed once",
        ) {
            val transportLifecycle = FakeAppUpdateTransportLifecycleRepository()
            val coordinator =
                AppShutdownCoordinator(
                    transportLifecycle,
                    FakeAppBackgroundWorkRepository(),
                    FakeMemoryCacheTrimRepository(),
                )

            coordinator.closeForTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)

            transportLifecycle.closeCount shouldBe 1
        }

        test(
            "given foreground trim memory when app lifecycle is handled then update transport lifecycle remains open",
        ) {
            val transportLifecycle = FakeAppUpdateTransportLifecycleRepository()
            val coordinator =
                AppShutdownCoordinator(
                    transportLifecycle,
                    FakeAppBackgroundWorkRepository(),
                    FakeMemoryCacheTrimRepository(),
                )

            coordinator.closeForTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN - 1)

            transportLifecycle.closeCount shouldBe 0
        }

        test("given low memory callback when app lifecycle is handled then update transport lifecycle is closed once") {
            val transportLifecycle = FakeAppUpdateTransportLifecycleRepository()
            val coordinator =
                AppShutdownCoordinator(
                    transportLifecycle,
                    FakeAppBackgroundWorkRepository(),
                    FakeMemoryCacheTrimRepository(),
                )

            coordinator.closeForLowMemory()

            transportLifecycle.closeCount shouldBe 1
        }

        test("given ui hidden and background trim levels then data caches trim with matching aggressiveness") {
            val transportLifecycle = FakeAppUpdateTransportLifecycleRepository()
            val memoryTrim = FakeMemoryCacheTrimRepository()
            val coordinator = AppShutdownCoordinator(transportLifecycle, FakeAppBackgroundWorkRepository(), memoryTrim)

            coordinator.closeForTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            coordinator.closeForTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)

            transportLifecycle.closeCount shouldBe 2
            memoryTrim.trimCalls shouldBe listOf(false, true)
        }

        test("given transport close fails when resources close then failure is reported and shutdown continues") {
            val closeError = IllegalStateException("close failed")
            val transportLifecycle = FakeAppUpdateTransportLifecycleRepository(closeError = closeError)
            val coordinator =
                AppShutdownCoordinator(
                    transportLifecycle,
                    FakeAppBackgroundWorkRepository(),
                    FakeMemoryCacheTrimRepository(),
                )
            val failures = mutableListOf<Throwable>()

            coordinator.closeAppResources(onCloseFailure = failures::add)

            transportLifecycle.closeCount shouldBe 1
            failures.single() shouldBe closeError
        }
    }
}

private class FakeAppBackgroundWorkRepository : AppBackgroundWorkRepository {
    var cancelCount: Int = 0
        private set

    override fun cancelAppBackgroundWork() {
        cancelCount += 1
    }
}

private class FakeAppUpdateTransportLifecycleRepository(private val closeError: Throwable? = null) :
    AppUpdateTransportLifecycleRepository {
    var closeCount: Int = 0
        private set

    override fun closeUpdateTransport() {
        closeCount += 1
        closeError?.let { throw it }
    }
}

private class FakeMemoryCacheTrimRepository : MemoryCacheTrimRepository {
    val trimCalls = mutableListOf<Boolean>()

    override fun trimCaches(aggressive: Boolean) {
        trimCalls += aggressive
    }
}
