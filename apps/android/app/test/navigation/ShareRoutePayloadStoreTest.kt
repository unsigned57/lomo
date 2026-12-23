package com.lomo.app.navigation

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files

class ShareRoutePayloadStoreTest : AppFunSpec() {
    private val folder by lazy { Files.createTempDirectory("lomo share").toFile() }
    private var now = 1_780_000_000_000L

    private fun reopen() = ShareRoutePayloadStore(folder) { now }

    init {
        afterTest { folder.deleteRecursively() }

        test("sharing survives a restart and can be consumed exactly once across further restarts") {
            val original = reopen()
            val body = "计划 #trip\n\n![[photo.png]]"
            val key = original.putMemoContent(body)
            reopen().consumeMemoContent(key) shouldBe body
            original.consumeMemoContent(key) shouldBe null
            reopen().consumeMemoContent(key) shouldBe null
            reopen().consumeMemoContent("missing") shouldBe null
        }

        test("two simultaneous consumers receive one copy, never a second delivery from disk") {
            val store = reopen()
            val key = store.putMemoContent("only once")
            val received = coroutineScope {
                listOf(store, reopen()).map { async(Dispatchers.IO) { it.consumeMemoContent(key) } }.awaitAll()
            }
            received.filterNotNull() shouldBe listOf("only once")
            reopen().consumeMemoContent(key) shouldBe null
        }

        test("expired or evicted notes cannot be recovered after a restart") {
            val store = reopen()
            val keys = List(65) {
                now += 2_000L
                store.putMemoContent("memo-$it")
            }
            reopen().consumeMemoContent(keys.first()) shouldBe null
            reopen().consumeMemoContent(keys[1]) shouldBe "memo-1"
            now += 600_001L
            reopen().consumeMemoContent(keys.last()) shouldBe null
            store.consumeMemoContent(keys.last()) shouldBe null
        }

        test("an unavailable disk cache still permits a one-time handoff in the current session") {
            val blocked = folder.resolve("unavailable").apply { writeText("occupied") }
            val store = ShareRoutePayloadStore(blocked)
            val key = store.putMemoContent("offline")
            store.consumeMemoContent(key) shouldBe "offline"
            store.consumeMemoContent(key) shouldBe null
        }
    }
}
