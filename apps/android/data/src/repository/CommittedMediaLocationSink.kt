package com.lomo.data.repository

import com.lomo.data.engine.media.MediaPromotePlan
import com.lomo.data.engine.store.StoreReadPort

/** Plans identify draft previews. Rust may rewrite their paths during the memo transaction. */
interface CommittedMediaLocationSink {
    fun publishCommittedMedia(plans: List<MediaPromotePlan>, committedImages: () -> List<String>)
}

internal fun StoreReadPort.committedImages(memoId: String): List<String> =
    checkNotNull(getMemo(memoId)) { "Committed memo $memoId is absent from the projection" }.summary.imageUrls
