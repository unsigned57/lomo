package com.lomo.ui.util

import com.lomo.ui.testing.UiComponentsFunSpec
import io.kotest.matchers.shouldBe

class SynchronizedLruStoreTest : UiComponentsFunSpec() {
    init {
        test("get promotes entry so next insert evicts the least recently used key") {
            val store = SynchronizedLruStore<String, String>(maxEntries = 2)

            store.put("first", "a")
            store.put("second", "b")
            store.get("first") shouldBe "a"

            store.put("third", "c")

            store.get("first") shouldBe "a"
            store.get("second") shouldBe null
            store.get("third") shouldBe "c"
        }
    }

    init {
        test("snapshot and clear expose current contents without retaining stale entries") {
            val store = SynchronizedLruStore<String, Int>(maxEntries = 3)

            store.put("one", 1)
            store.put("two", 2)

            store.snapshot() shouldBe mapOf("one" to 1, "two" to 2)

            store.clear()

            store.snapshot() shouldBe emptyMap<String, Int>()
            store.get("one") shouldBe null
        }
    }
}
