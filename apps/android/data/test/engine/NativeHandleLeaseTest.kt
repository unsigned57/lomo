package com.lomo.data.engine

import com.lomo.data.testing.DataFunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NativeHandleLeaseTest : DataFunSpec() {
    init {
        test(
            "given reader interruption fails when closing then handle release still runs and the failure is surfaced",
        ) {
            val failure = IllegalStateException("native wake failed")
            val lease = NativeHandleLease { throw failure }
            var released = false
            shouldThrow<IllegalStateException> {
                lease.closeOnce { released = true }
            } shouldBe failure
            released shouldBe true
            shouldThrow<IllegalStateException> { lease.withRead { error("closed handle") } }
        }
        test("given open lease when withRead runs then block value is returned") {
            val lease = NativeHandleLease { }
            lease.withRead { 7 } shouldBe 7
        }

        test("given closed lease when withRead is requested then boundary rejects") {
            val lease = NativeHandleLease { }
            val closed = lease.closeOnce { }
            closed shouldBe true
            shouldThrow<IllegalStateException> {
                lease.withRead { error("must not enter") }
            }.message shouldBe "Native engine is closed"
        }

        test("given in-flight reader when close starts then close waits for reader then runs once") {
            val lease = NativeHandleLease { }
            val readerEntered = CountDownLatch(1)
            val releaseReader = CountDownLatch(1)
            val closeStarted = CountDownLatch(1)
            val closeBodyCount = AtomicInteger(0)
            val order = mutableListOf<String>()
            val orderLock = Any()

            val reader =
                Thread {
                    lease.withRead {
                        synchronized(orderLock) { order += "reader-enter" }
                        readerEntered.countDown()
                        check(releaseReader.await(2, TimeUnit.SECONDS))
                        synchronized(orderLock) { order += "reader-exit" }
                    }
                }
            reader.start()
            check(readerEntered.await(2, TimeUnit.SECONDS))

            val closer =
                Thread {
                    closeStarted.countDown()
                    val ran =
                        lease.closeOnce {
                            closeBodyCount.incrementAndGet()
                            synchronized(orderLock) { order += "close-body" }
                        }
                    ran shouldBe true
                }
            closer.start()
            check(closeStarted.await(2, TimeUnit.SECONDS))
            releaseReader.countDown()
            reader.join(2_000)
            closer.join(2_000)
            // The strict order list is the deterministic witness that close waited for the reader:
            // a close body that ran while the read lease was held would append "close-body"
            // before "reader-exit".
            closeBodyCount.get() shouldBe 1
            synchronized(orderLock) {
                order shouldBe listOf("reader-enter", "reader-exit", "close-body")
            }
        }

        test("given concurrent close when both threads call closeOnce then body runs once") {
            val lease = NativeHandleLease { }
            val bodyCount = AtomicInteger(0)
            val barrier = CyclicBarrier(2)
            val workers =
                List(2) {
                    Thread {
                        barrier.await(2, TimeUnit.SECONDS)
                        lease.closeOnce {
                            bodyCount.incrementAndGet()
                        }
                    }
                }
            workers.forEach { it.start() }
            workers.forEach { it.join(2_000) }
            bodyCount.get() shouldBe 1
            lease.closeOnce { bodyCount.incrementAndGet() } shouldBe false
            bodyCount.get() shouldBe 1
        }
    }
}
