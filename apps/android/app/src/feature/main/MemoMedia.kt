package com.lomo.app.feature.main

import androidx.paging.PagingData
import androidx.paging.map
import com.lomo.app.provider.MediaLocations
import com.lomo.domain.model.Memo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest

internal data class MemoMedia(val rootDirectory: String?, val imageDirectory: String?, val imageMap: MediaLocations)

internal fun memoMedia(root: Flow<String?>, images: Flow<String?>, locations: Flow<MediaLocations>): Flow<MemoMedia> =
    combine(root, images, locations, ::MemoMedia).distinctUntilChanged()

internal fun MemoUiMapper.mapPage(media: MemoMedia, page: PagingData<Memo>): PagingData<MemoUiModel> =
    page.map { memo -> mapToUiModel(memo, media.rootDirectory, media.imageDirectory, media.imageMap) }

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun Flow<List<Memo>>.mapToUiModels(
    rootDirectory: Flow<String?>,
    imageDirectory: Flow<String?>,
    imageMap: Flow<MediaLocations>,
    memoUiMapper: MemoUiMapper,
): Flow<List<MemoUiModel>> = combine(this, memoMedia(rootDirectory, imageDirectory, imageMap), ::Pair)
    .distinctUntilChanged()
    .mapLatest { (memos, media) ->
        memoUiMapper.mapToUiModels(memos, media.rootDirectory, media.imageDirectory, media.imageMap)
    }
