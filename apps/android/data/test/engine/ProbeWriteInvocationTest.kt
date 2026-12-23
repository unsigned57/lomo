package com.lomo.data.engine

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class ProbeWriteInvocationTest :
    FunSpec({
        test("given an invocation when retrying the same write then preserve its command identity") {
            val invocation = ProbeWriteInvocation.newInvocation("engine-history-seed")
            invocation.operationId(0) shouldBe invocation.operationId(0)
            invocation.operationId(1) shouldNotBe invocation.operationId(0)
            ProbeWriteInvocation.newInvocation(
                "engine-history-seed",
            ).operationId(0) shouldNotBe invocation.operationId(0)
        }
        test("given a negative write index when issuing a command then reject it") {
            shouldThrow<IllegalArgumentException> { ProbeWriteInvocation.newInvocation("probe").operationId(-1) }
        }
    })
