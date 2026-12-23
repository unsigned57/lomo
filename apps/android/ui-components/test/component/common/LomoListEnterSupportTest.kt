package com.lomo.ui.component.common

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class LomoListEnterSupportTest :
    FunSpec({
        test("given a pending creation when a deep page replaces the loaded window then loaded rows stay visible") {
            val registry = EnterAnimationRegistry()
            registry.beginPendingEnter(setOf("absolute-head"))
            val rows = listOf(TestRow("rank-300"), TestRow("rank-301"))
            val detection = resolveEnteringIds(registry.enterState.value, rows, { it.key }, { it.provisional })
            detection.enteringIds shouldBe emptySet()
            detection.heldIds shouldBe emptySet()
        }

        test(
            "given an engine-provisional publish before commit acknowledgement then only the provisional row stays held",
        ) {
            val registry = EnterAnimationRegistry()
            registry.beginPendingEnter(setOf("old-head", "other"))
            val rows =
                listOf(
                    TestRow("new", provisional = true),
                    TestRow("old-head"),
                    TestRow("other"),
                )
            val detection = resolveEnteringIds(registry.enterState.value, rows, { it.key }, { it.provisional })
            detection.enteringIds shouldBe emptySet()
            detection.heldIds shouldBe setOf("new")
        }

        test("given an unrelated head when commit binds then only the committed identity stays held") {
            val registry = EnterAnimationRegistry()
            val request = registry.beginPendingEnter(setOf("old"))
            registry.bindPendingEnter(request, "created")
            val rows = listOf(TestRow("unrelated"), TestRow("created"), TestRow("old"))
            val held = resolveEnteringIds(registry.enterState.value, rows, { it.key }, { it.provisional })
            held.heldIds shouldBe setOf("created")
            held.enteringIds shouldBe emptySet()
            registry.startPendingEnter(request)
            val detection = resolveEnteringIds(registry.enterState.value, rows, { it.key }, { it.provisional })
            detection.heldIds shouldBe emptySet()
            detection.enteringIds shouldBe setOf("created")
            registry.enterState.value.pendingEnter shouldBe null
        }

        test("given no loaded baseline when a provisional first row publishes then it stays held") {
            val registry = EnterAnimationRegistry()
            val request = registry.beginPendingEnter(emptySet())
            val empty =
                resolveEnteringIds(registry.enterState.value, emptyList<TestRow>(), { it.key }, { it.provisional })
            empty.heldIds shouldBe emptySet()
            val provisional =
                resolveEnteringIds(
                    registry.enterState.value,
                    listOf(TestRow("first", provisional = true)),
                    { it.key },
                    { it.provisional },
                )
            provisional.heldIds shouldBe setOf("first")
            registry.bindPendingEnter(request, "first")
            registry.startPendingEnter(request)
            val entering =
                resolveEnteringIds(registry.enterState.value, listOf(TestRow("first")), { it.key }, { it.provisional })
            entering.enteringIds shouldBe setOf("first")
        }

        test("given no loaded baseline when a durable first row publishes then the hold does not blind it") {
            val registry = EnterAnimationRegistry()
            registry.beginPendingEnter(emptySet())
            val detection =
                resolveEnteringIds(registry.enterState.value, listOf(TestRow("first")), { it.key }, { it.provisional })
            detection.heldIds shouldBe emptySet()
        }

        test("given a canceled request when late acknowledgements arrive then they cannot affect its replacement") {
            val registry = EnterAnimationRegistry()
            val stale = registry.beginPendingEnter(emptySet())
            registry.cancelEnterRequest(stale)
            val current = registry.beginPendingEnter(setOf("old"))
            registry.bindPendingEnter(stale, "wrong")
            registry.startPendingEnter(stale)
            registry.cancelEnterRequest(stale)
            registry.enterState.value.pendingEnter shouldBe PendingEnter.Creating(current, setOf("old"))
            registry.enterState.value.activeEnters shouldBe emptySet()
        }

        test("given an uncommitted request when viewport acknowledgement arrives then invalid ordering is rejected") {
            val registry = EnterAnimationRegistry()
            val request = registry.beginPendingEnter(emptySet())
            shouldThrow<IllegalStateException> { registry.startPendingEnter(request) }
            registry.enterState.value.activeEnters shouldBe emptySet()
        }

        test("given an active identity absent from the window when another page arrives then motion never transfers") {
            val registry = EnterAnimationRegistry()
            val request = registry.beginPendingEnter(emptySet())
            registry.bindPendingEnter(request, "created")
            registry.startPendingEnter(request)
            val detection =
                resolveEnteringIds(registry.enterState.value, listOf(TestRow("other")), { it.key }, { it.provisional })
            detection.enteringIds shouldBe emptySet()
            registry.settleEnter("created")
            registry.enterState.value.activeEnters shouldBe emptySet()
        }

        test("given active and pending entries when cleared then all holds and motions are released") {
            val registry = EnterAnimationRegistry()
            val first = registry.beginPendingEnter(emptySet())
            registry.bindPendingEnter(first, "first")
            registry.startPendingEnter(first)
            val second = registry.beginPendingEnter(setOf("first"))
            registry.clear()
            registry.bindPendingEnter(second, "second")
            registry.startPendingEnter(second)
            registry.enterState.value shouldBe EnterAnimationState()
        }
    })

private data class TestRow(val key: String, val provisional: Boolean = false)
