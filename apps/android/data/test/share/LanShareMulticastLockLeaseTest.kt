package com.lomo.data.share

import com.lomo.data.testing.DataFunSpec
import io.kotest.matchers.shouldBe

class LanShareMulticastLockLeaseTest : DataFunSpec() {
    init {
        test("discovery alone acquires and releases multicast lock") {
            val counts = LeaseCallbackCounts()
            val lease = counts.createLease()

            lease.acquire(LanShareMulticastLockOwner.Discovery)
            lease.release(LanShareMulticastLockOwner.Discovery)

            counts.acquireCount shouldBe 1
            counts.releaseCount shouldBe 1
        }

        test("service and discovery keep multicast lock until both release") {
            val counts = LeaseCallbackCounts()
            val lease = counts.createLease()

            lease.acquire(LanShareMulticastLockOwner.Service)
            lease.acquire(LanShareMulticastLockOwner.Discovery)
            lease.release(LanShareMulticastLockOwner.Discovery)
            lease.release(LanShareMulticastLockOwner.Service)

            counts.acquireCount shouldBe 1
            counts.releaseCount shouldBe 1
        }

        test("duplicate acquire or release for same owner is idempotent") {
            val counts = LeaseCallbackCounts()
            val lease = counts.createLease()

            lease.acquire(LanShareMulticastLockOwner.Discovery)
            lease.acquire(LanShareMulticastLockOwner.Discovery)
            lease.release(LanShareMulticastLockOwner.Discovery)
            lease.release(LanShareMulticastLockOwner.Discovery)

            counts.acquireCount shouldBe 1
            counts.releaseCount shouldBe 1
        }
    }

    private class LeaseCallbackCounts {
        var acquireCount = 0
            private set
        var releaseCount = 0
            private set

        fun createLease(): LanShareMulticastLockLease = LanShareMulticastLockLease(
            acquireLock = { acquireCount++ },
            releaseLock = { releaseCount++ },
        )
    }
}
