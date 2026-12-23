package com.lomo.data.engine.media

import com.lomo.domain.model.DraftId
import com.lomo.domain.model.RecoverableDraftFailure

/**
 * Draft-scoped staged-media view over the Rust durable stage ledger.
 *
 * The Rust media owner holds the authoritative artifact/lease records; this class is only the
 * Kotlin-side protocol adapter. Staged bytes stay alive while any holder still leases them, so a
 * memo operation committing one draft's media never destroys bytes another draft still needs.
 *
 * Identities are artifact ids (content digests), never basenames. A destination only selects which
 * record a discarding draft is referring to; it is never the storage identity.
 */
class PendingMediaStageRegistry(private val mediaPort: MediaPort, private val stageRoot: () -> String) {
    /**
     * Records a freshly staged artifact against the importing draft.
     * Returns the owner-resolved, collision-free destination the caller must embed in markdown.
     */
    fun record(staged: MediaStagedFacts, draftId: DraftId): MediaStageRecord = mediaPort.recordStageLease(
        staged = staged,
        ownerKind = MediaStageOwnerKind.Draft,
        ownerId = draftId.value,
    )

    /**
     * Transfers this draft's claims to the frozen operation and returns the promote plans.
     *
     * Records already transferred to the same operation are included, so a retried submit keeps
     * the identical frozen plans instead of losing them.
     */
    fun plansForOperation(operationId: String, draftId: DraftId): List<MediaPromotePlan> =
        transfer(operationId, MediaStageOwnerKind.Draft, draftId.value)

    private fun transfer(operationId: String, owner: MediaStageOwnerKind, id: String): List<MediaPromotePlan> {
        require(operationId.isNotBlank()) { "media promote operationId must be non-blank" }
        val root = stageRoot()
        val pending = MediaStageOwnerKind.PendingOperation
        val claims = mediaPort.stageRecordsForOwner(root, owner, id)
        val prior = mediaPort.stageRecordsForOwner(root, pending, operationId)
        val records = (claims + prior).distinctBy(MediaStageRecord::artifactId)
        if (owner == MediaStageOwnerKind.Draft) {
            val missing = records.filterNot { it.stagedBytesPresent }
            if (missing.isNotEmpty()) throw RecoverableDraftFailure(missing.map { it.suggestedFinalRelativePath })
        }
        return records.map { record ->
            mediaPort.transferStageLease(
                mediaRoot = root,
                from = MediaStageLease(record.artifactId, owner, id),
                to = MediaStageLease(record.artifactId, pending, operationId),
            )
            MediaPromotePlan(operationId, record.toStagedFacts(), record.suggestedFinalRelativePath)
        }
    }

    /** Stages a caller-owned temp file (inbox drop) under the shared media stage root. */
    fun stageIncoming(tempPath: String, humanNameHint: String): MediaStagedFacts = mediaPort.stageMedia(
        mediaRoot = stageRoot(),
        sourceKind = MediaSourceKind.StagedTemp,
        sourcePath = tempPath,
        humanNameHint = humanNameHint,
    )

    /**
     * Records a freshly staged artifact against an incoming transfer (sync inbox drop). The file's
     * staged bytes stay alive under this owner until its import commits or the drop is discarded.
     */
    fun recordIncoming(staged: MediaStagedFacts, ownerId: String): MediaStageRecord = mediaPort.recordStageLease(
        staged = staged,
        ownerKind = MediaStageOwnerKind.IncomingTransfer,
        ownerId = ownerId,
    )

    /**
     * Transfers an incoming transfer's claims to the frozen operation and returns the promote plans.
     * Mirrors [plansForOperation]: records already transferred to the same operation are included,
     * so a retried resolution keeps the identical frozen plans.
     */
    fun plansForIncomingOperation(operationId: String, ownerId: String): List<MediaPromotePlan> =
        transfer(operationId, MediaStageOwnerKind.IncomingTransfer, ownerId)

    fun releaseIncoming(ownerId: String) {
        release(MediaStageOwnerKind.IncomingTransfer, ownerId)
    }

    /**
     * Every staged-media record the ledger still attributes to one draft — the restart
     * reconciliation view. Includes rows whose `stagedBytesPresent` is false so callers can
     * detect references that can never be promoted.
     */
    fun draftRecords(draftId: DraftId): List<MediaStageRecord> =
        mediaPort.stageRecordsForOwner(stageRoot(), MediaStageOwnerKind.Draft, draftId.value)

    /**
     * Releases every lease one draft still owns and returns the released records so callers can
     * evict resolution caches. Staged bytes die only when no other holder still leases them.
     */
    fun releaseDraft(draftId: DraftId): List<MediaStageRecord> = release(MediaStageOwnerKind.Draft, draftId.value)

    private fun release(owner: MediaStageOwnerKind, id: String): List<MediaStageRecord> {
        val root = stageRoot()
        val records = mediaPort.stageRecordsForOwner(root, owner, id)
        records.forEach { record ->
            mediaPort.releaseStageLease(
                mediaRoot = root,
                lease = MediaStageLease(record.artifactId, owner, id),
            )
        }
        return records
    }

    /**
     * Releases one draft's claim on the record whose owner-resolved relative path equals
     * [destinationKey]. Returns the resolved destination when a draft-owned record matched,
     * else null. Matching is exact — a basename never releases another directory's record.
     */
    fun releaseDraftDestination(draftId: DraftId, destinationKey: String): String? {
        val key = destinationKey.trim()
        if (key.isEmpty()) return null
        val root = stageRoot()
        val match =
            mediaPort
                .stageRecordsForOwner(root, MediaStageOwnerKind.Draft, draftId.value)
                .firstOrNull { record ->
                    record.suggestedFinalRelativePath == key
                } ?: return null
        mediaPort.releaseStageLease(
            mediaRoot = root,
            lease = MediaStageLease(match.artifactId, MediaStageOwnerKind.Draft, draftId.value),
        )
        return match.suggestedFinalRelativePath
    }
}
