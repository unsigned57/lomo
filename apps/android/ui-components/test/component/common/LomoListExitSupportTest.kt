package com.lomo.ui.component.common

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.collections.immutable.toImmutableList

private data class TestItem(val id: String, val content: String = "")
private fun testKey(item: TestItem): String = item.id

class LomoListExitSupportTest :
    FunSpec({
        test(
            "given deletion mixed with page growth when source keys update then a settled committed exit is released",
        ) {
            for (nextIds in listOf(listOf("a", "x", "c", "d"), listOf("x", "a", "z", "c"))) {
                val tracker = IncrementalSourceKeyTracker(::testKey)
                tracker.keysFor(listOf(TestItem("a"), TestItem("b"), TestItem("c")))
                val registry = ExitAnimationRegistry<TestItem>()
                registry.beginExit("b", TestItem("b"), "a")
                registry.markExitAnimationSettled("b")
                registry.markExitMutationCommitted("b")

                registry.updateSourceKeys(tracker.keysFor(nextIds.map { TestItem(it) }))

                registry.entries.value shouldBe emptyMap()
            }
        }

        test("no deleting ids yields all source items with no exit phase") {
            val source = listOf(TestItem("a"), TestItem("b"), TestItem("c"))

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = emptyMap(),
            )

            result.map { it.item } shouldContainExactly source
            result.map { it.exitPhase } shouldContainExactly listOf(null, null, null)
        }

        test("deleting id still in source appears in-place with exiting phase and snapshotMemo holds the live value") {
            val source = listOf(TestItem("a"), TestItem("b", "live"), TestItem("c"))
            val activeExits = mapOf(
                "b" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("b", "snapshot"),
                    anchoredAfterKey = "a",
                ),
            )

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = activeExits,
            )

            result.map { it.item.id } shouldContainExactly listOf("a", "b", "c")
            result.map { it.exitPhase } shouldContainExactly listOf(null, LomoListExitPhase.Exiting, null)
            result[1].snapshotMemo.content shouldBe "snapshot"
        }

        test("animation-settled id still in source appears in-place with hidden phase") {
            val source = listOf(TestItem("a"), TestItem("b", "live"), TestItem("c"))
            val activeExits = mapOf(
                "b" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("b", "snapshot"),
                    anchoredAfterKey = "a",
                    animationSettled = true,
                    mutationCommitted = true,
                    sourceAbsent = false,
                ),
            )

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = activeExits,
            )

            result.map { it.item.id } shouldContainExactly listOf("a", "b", "c")
            result.map { it.exitPhase } shouldContainExactly listOf(null, LomoListExitPhase.Hidden, null)
            result[1].isExiting shouldBe true
        }

        test("deleting id removed from source is retained at its anchoredAfterKey position") {
            val source = listOf(TestItem("a"), TestItem("c"))
            val activeExits = mapOf(
                "b" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("b"),
                    anchoredAfterKey = "a",
                ),
            )

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = activeExits,
            )

            result.map { it.item.id } shouldContainExactly listOf("a", "b", "c")
            result.map { it.exitPhase } shouldContainExactly listOf(null, LomoListExitPhase.Exiting, null)
        }

        test("multiple concurrent deletes preserve transitive order") {
            val source = listOf(TestItem("a"), TestItem("d"))
            val activeExits = mapOf(
                "b" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("b"),
                    anchoredAfterKey = "a",
                ),
                "c" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("c"),
                    anchoredAfterKey = "b",
                ),
            )

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = activeExits,
            )

            result.map { it.item.id } shouldContainExactly listOf("a", "b", "c", "d")
            result.all { it.item.id != "b" || it.exitPhase == LomoListExitPhase.Exiting } shouldBe true
            result.all { it.item.id != "c" || it.exitPhase == LomoListExitPhase.Exiting } shouldBe true
        }

        test("null anchoredAfterKey places item at the beginning of the list") {
            val source = listOf(TestItem("b"), TestItem("c"))
            val activeExits = mapOf(
                "a" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("a"),
                    anchoredAfterKey = null,
                ),
            )

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = activeExits,
            )

            result.map { it.item.id } shouldContainExactly listOf("a", "b", "c")
        }

        test("given an exit outside the anchored window then it is not relocated to the tail") {
            val source = listOf(TestItem("a"), TestItem("b"))
            val activeExits = mapOf(
                "c" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("c"),
                    anchoredAfterKey = "nonexistent",
                ),
            )

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = activeExits,
            )

            result.map { it.item.id } shouldContainExactly listOf("a", "b")
        }

        test("retained exits placed before existing source items do not shift other items keys") {
            val source = listOf(TestItem("b"), TestItem("c"))
            val activeExits = mapOf(
                "a" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("a"),
                    anchoredAfterKey = null,
                ),
            )

            val result = resolveExitRenderList(
                allItems = source,
                itemKey = ::testKey,
                activeExits = activeExits,
            )

            result.map { it.item.id } shouldContainExactly listOf("a", "b", "c")
        }

        test("ExitAnimationRegistry removes entries only after animation, mutation, and source absence complete") {
            val registry = ExitAnimationRegistry<TestItem>()
            registry.entries.value.isEmpty() shouldBe true

            registry.beginExit("a", TestItem("a"), "prev")
            registry.entries.value shouldBe mapOf(
                "a" to ExitAnimationRegistry.ExitEntry(
                    item = TestItem("a"),
                    anchoredAfterKey = "prev",
                    animationSettled = false,
                    mutationCommitted = false,
                    sourceAbsent = false,
                ),
            )

            registry.markExitAnimationSettled("a")
            registry.entries.value["a"]?.animationSettled shouldBe true
            registry.entries.value["a"]?.mutationCommitted shouldBe false
            registry.entries.value["a"]?.sourceAbsent shouldBe false

            registry.markExitMutationCommitted("a")
            registry.entries.value["a"]?.animationSettled shouldBe true
            registry.entries.value["a"]?.mutationCommitted shouldBe true
            registry.entries.value["a"]?.sourceAbsent shouldBe false

            registry.updateSourceKeys(setOf("a"))
            registry.entries.value.containsKey("a") shouldBe true

            registry.updateSourceKeys(emptySet())
            registry.entries.value.isEmpty() shouldBe true

            registry.beginExit("b", TestItem("b"), null)
            registry.clear()
            registry.entries.value.isEmpty() shouldBe true
        }

        test("ExitAnimationRegistry converges when mutation and source absence complete before animation settles") {
            val registry = ExitAnimationRegistry<TestItem>()

            registry.beginExit("a", TestItem("a"), null)
            registry.markExitMutationCommitted("a")
            registry.updateSourceKeys(emptySet())

            registry.entries.value.containsKey("a") shouldBe true
            registry.entries.value["a"]?.animationSettled shouldBe false
            registry.entries.value["a"]?.mutationCommitted shouldBe true
            registry.entries.value["a"]?.sourceAbsent shouldBe true

            registry.markExitAnimationSettled("a")

            registry.entries.value.isEmpty() shouldBe true
        }

        test("rollback removes the entry even when lifecycle conditions are partially complete") {
            val registry = ExitAnimationRegistry<TestItem>()

            registry.beginExit("a", TestItem("a"), null)
            registry.markExitAnimationSettled("a")
            registry.rollbackExit("a")

            registry.entries.value.isEmpty() shouldBe true
        }

        test("keys without duplicates are returned unchanged") {
            val base = listOf("a", "b", "c")
            uniqueMemoListRenderKeys(base) shouldContainExactly base
            uniqueMemoListRenderKeys(emptyList()) shouldContainExactly emptyList()
        }

        test("repeated keys are disambiguated while first occurrence and order are preserved") {
            val base = listOf("a", "b", "a", "c", "b")
            val result = uniqueMemoListRenderKeys(base)

            result.size shouldBe base.size
            result.toSet().size shouldBe base.size
            result[0] shouldBe "a"
            result[1] shouldBe "b"
            result[3] shouldBe "c"
            (result[2] == "a") shouldBe false
            (result[4] == "b") shouldBe false
        }

        test("disambiguated keys do not collide with literal keys in the same list") {
            val base = listOf("paging-placeholder-0", "memo-1", "memo-1", "memo-1\u0000dup-2")
            val result = uniqueMemoListRenderKeys(base)

            result.take(2) shouldContainExactly base.take(2)
            result.toSet().size shouldBe base.size
        }

        test("computeExitRenderKeyWindow unique-ifies only the loaded window") {
            val renderList = listOf(
                LomoListExitRenderEntry(item = TestItem("a"), snapshotMemo = TestItem("a"), exitPhase = null),
                LomoListExitRenderEntry(
                    item = TestItem("b"),
                    snapshotMemo = TestItem("b"),
                    exitPhase = LomoListExitPhase.Exiting,
                ),
            ).toImmutableList()

            val window = computeExitRenderKeyWindow(
                snapshotStartIndex = 300,
                renderList = renderList,
                itemKey = ::testKey,
            )

            window.keys.size shouldBe 2
            window.keyAt(300) shouldBe "a"
            window.keyAt(301) shouldBe "b"
            window.keyAt(0) shouldBe "placeholder-0"
            window.keyAt(500) shouldBe "placeholder-500"
        }

        test("duplicate ids in the loaded window are unique without scanning placeholders") {
            val renderList = listOf(
                LomoListExitRenderEntry(item = TestItem("a"), snapshotMemo = TestItem("a"), exitPhase = null),
                LomoListExitRenderEntry(item = TestItem("b"), snapshotMemo = TestItem("b"), exitPhase = null),
                LomoListExitRenderEntry(item = TestItem("a"), snapshotMemo = TestItem("a"), exitPhase = null),
            ).toImmutableList()

            val window = computeExitRenderKeyWindow(
                snapshotStartIndex = 10,
                renderList = renderList,
                itemKey = ::testKey,
            )

            window.keys.size shouldBe 3
            window.keys.toSet().size shouldBe 3
            window.keyAt(10) shouldBe "a"
            (window.keyAt(12) == "a") shouldBe false
        }

        test("append reuses the previous prefix and maps only the new page") {
            val previous = listOf("a", "b", "c")
            val next = listOf(TestItem("a"), TestItem("b"), TestItem("c"), TestItem("d"), TestItem("e"))

            incrementalSourceKeys(previous, next, ::testKey) shouldContainExactly listOf("a", "b", "c", "d", "e")
        }

        test("prepend reuses the previous suffix and maps only the new page") {
            val previous = listOf("c", "d", "e")
            val next = listOf(TestItem("a"), TestItem("b"), TestItem("c"), TestItem("d"), TestItem("e"))

            incrementalSourceKeys(previous, next, ::testKey) shouldContainExactly listOf("a", "b", "c", "d", "e")
        }

        test("unchanged identities reuse the previous key list instance") {
            val previous = listOf("a", "b", "c")
            val next = listOf(TestItem("a"), TestItem("b"), TestItem("c"))

            incrementalSourceKeys(previous, next, ::testKey) shouldBe previous
        }

        test("same-size middle identity change rebuilds the key list") {
            val previous = listOf("a", "b", "c")
            val next = listOf(TestItem("a"), TestItem("x"), TestItem("c"))

            incrementalSourceKeys(previous, next, ::testKey) shouldContainExactly listOf("a", "x", "c")
        }
    })
