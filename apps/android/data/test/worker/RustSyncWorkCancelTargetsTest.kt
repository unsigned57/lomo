package com.lomo.data.worker

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder

class RustSyncWorkCancelTargetsTest :
    FunSpec({
        test("cancel targets include the persisted names of periodic, cold audit, oneshot and deferred work") {
            RustSyncWorker.cancelTargets().shouldContainExactlyInAnyOrder(
                "com.lomo.data.worker.RustSyncWorker",
                "com.lomo.data.worker.RustSyncWorker:oneshot",
                "com.lomo.data.worker.RustSyncWorker:deferred",
                "com.lomo.data.worker.RustSyncWorker:cold-audit",
            )
        }
    })
