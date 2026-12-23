// adversarial-audit: the generation watermark inside StoreInvalidationBus has exactly one
// authority — the session's activation counter. A projection-only re-anchor (archive import)
// must never consume a session generation, and a genuinely stale generation must still throw.
package com.lomo.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ReanchorCollisionContractTest :
    FunSpec({
        test(
            "archive import then next workspace activation reanchor does not collide; stale generation still rejected",
        ) {
            val bus = StoreInvalidationBus()

            // First activation: session mints generation 1.
            bus.reanchor(generation = 1, highWaterRevision = 5)
            bus.publications.value.coreRevision shouldBe 5

            // Archive import replaces the projection without an activation — it must not consume
            // a generation the session counter will still issue.
            bus.reanchorProjection(highWaterRevision = 2)

            // Second activation: session mints generation 2 — a new generation, not an equality
            // collision against the projection re-anchor.
            bus.reanchor(generation = 2, highWaterRevision = 9)
            bus.publications.value.coreRevision shouldBe 9

            // A replayed or regressed generation is still a protocol violation.
            shouldThrow<IllegalArgumentException> {
                bus.reanchor(generation = 2, highWaterRevision = 10)
            }
            shouldThrow<IllegalArgumentException> {
                bus.reanchor(generation = 1, highWaterRevision = 11)
            }
        }
    })
