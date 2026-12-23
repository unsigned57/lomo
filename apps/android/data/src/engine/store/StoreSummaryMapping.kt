package com.lomo.data.engine.store

import com.lomo.data.reminder.toDomainMarker

internal fun com.lomo.nativebridge.StoreMemoSummary.toStoreSummary(): StoreMemoSummary = StoreMemoSummary(
    memoId = memoId,
    sourcePath = sourcePath,
    fileFingerprint = fileFingerprint,
    updatedAtMs = updatedAtMs,
    createdAtMs = createdAtMs,
    hasTodo = hasTodo,
    hasUrl = hasUrl,
    hasAttachment = hasAttachment,
    isPinned = isPinned,
    isTrashed = isTrashed,
    bodyPreview = bodyPreview,
    contentRevision = contentRevision.toLong(),
    rank = rank,
    tags = tags,
    imageUrls = imageUrls,
    reminders = reminders.map { reminder -> reminder.toDomainMarker() },
    isPending = isPending,
    charCount = charCount,
    backlinkCount = Math.toIntExact(backlinkCount.toLong()),
    timePart = timePart,
)

internal fun StoreMemoFilters.toNativeFilters(): com.lomo.nativebridge.StoreMemoFilters =
    com.lomo.nativebridge.StoreMemoFilters(
        tag = tag,
        tagSubtree = tagSubtree,
        dateFromInclusiveMs = dateFromInclusiveMs,
        dateUntilExclusiveMs = dateUntilExclusiveMs,
        hasTodo = hasTodo,
        hasAttachment = hasAttachment,
        hasUrl = hasUrl,
        pinnedOnly = pinnedOnly,
        includeTrash = includeTrash,
        trashOnly = trashOnly,
    )
