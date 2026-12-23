package com.lomo.data.engine.store

import com.lomo.domain.model.GalleryMemo
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoContentKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val MARKDOWN_FILE_EXTENSION = ".md"
private val FALLBACK_DATE_KEY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy_MM_dd")

internal fun sourcePathToDateKey(sourcePath: String, createdAtMs: Long): String = sourcePath
    .substringAfterLast('/')
    .let { name ->
        if (name.endsWith(MARKDOWN_FILE_EXTENSION, ignoreCase = true)) {
            name.dropLast(MARKDOWN_FILE_EXTENSION.length)
        } else {
            name
        }
    }
    .ifBlank {
        Instant
            .ofEpochMilli(createdAtMs)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
            .format(FALLBACK_DATE_KEY)
    }

internal fun StoreMemoSummary.toDomainMemo(
    body: String,
    contentKind: MemoContentKind = MemoContentKind.Preview,
): Memo {
    val dateKey = sourcePathToDateKey(sourcePath, createdAtMs)
    val localDate: LocalDate? =
        // behavior-contract: silent-result-ok: invalid epoch remains displayable without date
        runCatching {
            Instant.ofEpochMilli(createdAtMs).atZone(ZoneId.systemDefault()).toLocalDate()
        }.getOrNull()
    return Memo(
        id = memoId,
        timestamp = createdAtMs,
        updatedAt = updatedAtMs,
        content = body,
        rawContent = body,
        dateKey = dateKey,
        timePart = timePart,
        localDate = localDate,
        tags = tags,
        imageUrls = imageUrls,
        isPinned = isPinned,
        isDeleted = isTrashed,
        isPending = isPending,
        reminders = reminders,
        contentRevision = contentRevision,
        fileFingerprint = fileFingerprint,
        contentKind = contentKind,
        projectedCharCount = charCount,
        backlinkCount = backlinkCount,
    )
}

internal fun StoreMemoSnapshot.toDomainMemo(): Memo =
    summary.toDomainMemo(body = body, contentKind = MemoContentKind.Full)

internal fun StoreGalleryItem.toDomainGalleryMemo(): GalleryMemo = GalleryMemo(
    id = memoId,
    timestamp = createdAtMs,
    updatedAt = updatedAtMs,
    dateKey = sourcePathToDateKey(sourcePath, createdAtMs),
    timePart = timePart,
    imageUrls = imageUrls,
    isPinned = isPinned,
    contentRevision = contentRevision,
    fileFingerprint = fileFingerprint,
    layoutBandId = layoutBandId ?: memoId,
    primaryImageGeometry = primaryImageGeometry,
)
