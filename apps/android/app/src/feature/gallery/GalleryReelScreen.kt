package com.lomo.app.feature.gallery

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.lomo.app.R
import com.lomo.app.benchmark.BenchmarkAnchorContract
import com.lomo.app.feature.image.galleryBackgroundImageRequest
import com.lomo.app.feature.image.rememberImageChromeTapInteractions
import com.lomo.app.feature.memo.MemoMenuSelection
import com.lomo.app.feature.memo.memoMenuSelection
import com.lomo.app.presentation.markdown.MemoVideoPoster
import com.lomo.app.presentation.markdown.MemoVideoTile
import com.lomo.app.presentation.markdown.ReelChrome
import com.lomo.app.util.isVideoAttachment
import com.lomo.ui.benchmark.benchmarkAnchorRoot
import com.lomo.ui.component.image.RetainedAsyncImage
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.HazeColorEffect
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.flow.collectLatest
import me.saket.telephoto.zoomable.EnabledZoomGestures
import me.saket.telephoto.zoomable.ZoomSpec
import me.saket.telephoto.zoomable.coil.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.rememberZoomableState

private const val GALLERY_REEL_SCROLL_LOCK_THRESHOLD = 0.01f
private const val GALLERY_REEL_MAX_ZOOM_FACTOR = 5f
private const val GALLERY_REEL_SINGLE_PAGE_THRESHOLD = 1
private const val GALLERY_REEL_PAGE_INDEX_OFFSET = 1

private val GalleryReelBackgroundBlur = HazeBlurStyle {
    blurRadius(72.dp)
    noiseFactor(0f)
    backgroundColor(Color.Black)
    colorEffects(listOf(HazeColorEffect.tint(Color.Black.copy(alpha = 0.4f))))
    fallbackColorEffect(HazeColorEffect.tint(Color.Black.copy(alpha = 0.4f)))
}

private data class GalleryReelActiveImageState(val memoId: String, val currentPage: Int, val pageCount: Int)

@Composable
fun GalleryReelScreen(
    onTagClick: (String) -> Unit,
    request: GalleryReelRequest,
    onBackClick: () -> Unit,
    onTodoClick: (com.lomo.domain.model.Memo, com.lomo.domain.model.markdown.MarkdownSourceSpan) -> Unit,
    modifier: Modifier = Modifier,
    viewerMode: GalleryReelMode = GalleryReelMode.Gallery,
    memoChromeEnabled: Boolean = true,
    activeMemoDetail: com.lomo.app.feature.main.MemoUiModel? = null,
    onActiveMemoIdChanged: (String) -> Unit = {},
    onMemoAccess: (String) -> Unit = {},
    onShowMenu: ((MemoMenuSelection) -> Unit)? = null,
) {
    Box(
        modifier =
        modifier
            .fillMaxSize()
            .background(Color.Black)
            .benchmarkAnchorRoot(BenchmarkAnchorContract.GALLERY_REEL_ROOT),
    ) {
        if (request.entries.isEmpty()) {
            LaunchedEffect(Unit) {
                onBackClick()
            }
        } else {
            GalleryReelLoadedRoute(
                onTagClick = onTagClick,
                request = request,
                viewerMode = viewerMode,
                memoChromeEnabled = memoChromeEnabled,
                activeMemoDetail = activeMemoDetail,
                onActiveMemoIdChanged = onActiveMemoIdChanged,
                onMemoAccess = onMemoAccess,
                onBackClick = onBackClick,
                onShowMenu = onShowMenu,
                onTodoClick = onTodoClick,
            )
        }
    }
}

@Composable
private fun BoxScope.GalleryReelLoadedRoute(
    onTagClick: (String) -> Unit,
    request: GalleryReelRequest,
    viewerMode: GalleryReelMode,
    memoChromeEnabled: Boolean,
    activeMemoDetail: com.lomo.app.feature.main.MemoUiModel?,
    onActiveMemoIdChanged: (String) -> Unit,
    onMemoAccess: (String) -> Unit,
    onBackClick: () -> Unit,
    onShowMenu: ((MemoMenuSelection) -> Unit)?,
    onTodoClick: (com.lomo.domain.model.Memo, com.lomo.domain.model.markdown.MarkdownSourceSpan) -> Unit,
) {
    GalleryReelImmersiveSystemBars()

    val initialMemoIndex = request.initialMemoIndex.coerceIn(0, request.entries.lastIndex)
    val verticalPagerState =
        rememberPagerState(
            initialPage = initialMemoIndex,
            pageCount = { request.entries.size },
        )
    val launchMemoId = rememberSaveable { request.entries[initialMemoIndex].memoId }
    val launchImageIndex = rememberSaveable { request.initialImageIndex }
    var chromeVisibility by rememberSaveable {
        mutableStateOf(GalleryReelChromeVisibility.Visible)
    }
    var activeZoomFraction by remember { mutableFloatStateOf(0f) }
    var activeMemoId by rememberSaveable {
        mutableStateOf(launchMemoId)
    }
    val latestOnActiveMemoIdChanged by rememberUpdatedState(onActiveMemoIdChanged)
    LaunchedEffect(activeMemoId) {
        latestOnActiveMemoIdChanged(activeMemoId)
    }
    var activeImageIndicatorState by remember {
        val initialEntry = request.entries.getOrNull(initialMemoIndex)
        val initialImageCount = initialEntry?.let { it.imageUrls.size } ?: 0
        mutableStateOf(
            if (initialEntry != null && initialImageCount > GALLERY_REEL_SINGLE_PAGE_THRESHOLD) {
                GalleryReelActiveImageState(
                    memoId = initialEntry.memoId,
                    currentPage =
                    request.initialImageIndex.coerceIn(
                        0,
                        initialImageCount - GALLERY_REEL_PAGE_INDEX_OFFSET,
                    ),
                    pageCount = initialImageCount,
                )
            } else {
                null
            },
        )
    }
    var activeImageIndex by rememberSaveable { mutableIntStateOf(request.initialImageIndex) }
    val currentEntry = request.entries.getOrNull(verticalPagerState.currentPage)
    val activeImageUrl = currentEntry?.let { it.imageUrls.getOrNull(activeImageIndex) }
    val resolvedActiveMemo = activeMemoDetail?.takeIf { detail -> detail.memo.id == activeMemoId }
    val hazeState = rememberHazeState()

    GalleryReelScreenEffects(
        request = request,
        viewerMode = viewerMode,
        verticalPagerState = verticalPagerState,
        chromeVisibility = chromeVisibility,
        activeMemoId = activeMemoId,
        onActiveMemoIdChanged = { activeMemoId = it },
        onChromeVisibilityChanged = { chromeVisibility = it },
        onActiveZoomFractionChanged = { activeZoomFraction = it },
        onBackClick = onBackClick,
    )

    GalleryReelContent(
        hazeState = hazeState,
        activeImageUrl = activeImageUrl,
        onTagClick = onTagClick,
        request = request,
        activeEntry = currentEntry,
        activeMemoId = activeMemoId,
        currentMemo = resolvedActiveMemo,
        initialMemoIndex = initialMemoIndex,
        launchMemoId = launchMemoId,
        launchImageIndex = launchImageIndex,
        onMemoAccess = onMemoAccess,
        verticalPagerState = verticalPagerState,
        viewerMode = viewerMode,
        memoChromeEnabled = memoChromeEnabled,
        chromeVisibility = chromeVisibility,
        activeZoomFraction = activeZoomFraction,
        activeImageIndicatorState = activeImageIndicatorState,
        onBackClick = onBackClick,
        onShowMenu = onShowMenu,
        onToggleChrome = { chromeVisibility = toggleGalleryReelChromeVisibility(chromeVisibility) },
        onActiveZoomFractionChanged = { activeZoomFraction = it },
        onActiveImagePageChanged = { memoId, currentPage, pageCount ->
            activeImageIndex = currentPage
            activeImageIndicatorState =
                GalleryReelActiveImageState(
                    memoId = memoId,
                    currentPage = currentPage,
                    pageCount = pageCount,
                ).takeIf { pageCount > GALLERY_REEL_SINGLE_PAGE_THRESHOLD }
        },
        onTodoClick = onTodoClick,
    )
}

@Composable
private fun BoxScope.GalleryReelContent(
    hazeState: HazeState,
    activeImageUrl: String?,
    onTagClick: (String) -> Unit,
    request: GalleryReelRequest,
    activeEntry: GalleryReelEntry?,
    activeMemoId: String,
    currentMemo: com.lomo.app.feature.main.MemoUiModel?,
    initialMemoIndex: Int,
    launchMemoId: String,
    launchImageIndex: Int,
    onMemoAccess: (String) -> Unit,
    verticalPagerState: PagerState,
    viewerMode: GalleryReelMode,
    memoChromeEnabled: Boolean,
    chromeVisibility: GalleryReelChromeVisibility,
    activeZoomFraction: Float,
    activeImageIndicatorState: GalleryReelActiveImageState?,
    onBackClick: () -> Unit,
    onShowMenu: ((MemoMenuSelection) -> Unit)?,
    onToggleChrome: () -> Unit,
    onActiveZoomFractionChanged: (Float) -> Unit,
    onActiveImagePageChanged: (memoId: String, currentPage: Int, pageCount: Int) -> Unit,
    onTodoClick: (com.lomo.domain.model.Memo, com.lomo.domain.model.markdown.MarkdownSourceSpan) -> Unit,
) {
    // Only media is captured: the Glass chrome must never sample itself.
    Box(Modifier.fillMaxSize().hazeSource(hazeState).background(Color.Black)) {
        if (activeImageUrl != null && !activeImageUrl.isVideoAttachment()) {
            GalleryReelBackground(activeImageUrl)
        }
        if (viewerMode.allowsMemoPaging) {
            GalleryReelVerticalPager(
                request = request,
                launchMemoId = launchMemoId,
                launchImageIndex = launchImageIndex,
                onMemoAccess = onMemoAccess,
                verticalPagerState = verticalPagerState,
                chromeVisible = chromeVisibility == GalleryReelChromeVisibility.Visible,
                activeZoomFraction = activeZoomFraction,
                onImageClick = onToggleChrome,
                onActiveZoomFractionChanged = onActiveZoomFractionChanged,
                onActiveImagePageChanged = onActiveImagePageChanged,
            )
        } else {
            GalleryReelSingleMemoPage(
                entry = activeEntry ?: request.entries.getOrNull(initialMemoIndex),
                initialImageIndex = launchImageIndex,
                chromeVisible = chromeVisibility == GalleryReelChromeVisibility.Visible,
                onImageClick = onToggleChrome,
                onActiveZoomFractionChanged = onActiveZoomFractionChanged,
                onActiveImagePageChanged = onActiveImagePageChanged,
            )
        }
    }
    GalleryReelChrome(
        hazeState = hazeState,
        onTagClick = onTagClick,
        activeMemoId = activeMemoId,
        memo = currentMemo,
        memoChromeEnabled = memoChromeEnabled,
        chromeVisibility = chromeVisibility,
        imageIndicatorState = activeImageIndicatorState,
        onBackClick = onBackClick,
        onShowMenu = onShowMenu,
        onTodoClick = onTodoClick,
    )
}

@Composable
private fun GalleryReelBackground(imageUrl: String) {
    val context = LocalContext.current
    val model = remember(imageUrl, context) { galleryBackgroundImageRequest(context, imageUrl) }
    RetainedAsyncImage(
        model = model,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .fillMaxSize()
            .hazeBlur(input = HazeInput.Content, style = GalleryReelBackgroundBlur),
    )
}

@Composable
private fun GalleryReelVerticalPager(
    request: GalleryReelRequest,
    launchMemoId: String,
    launchImageIndex: Int,
    onMemoAccess: (String) -> Unit,
    verticalPagerState: PagerState,
    chromeVisible: Boolean,
    activeZoomFraction: Float,
    onImageClick: () -> Unit,
    onActiveZoomFractionChanged: (Float) -> Unit,
    onActiveImagePageChanged: (memoId: String, currentPage: Int, pageCount: Int) -> Unit,
) {
    VerticalPager(
        state = verticalPagerState,
        modifier = Modifier.fillMaxSize(),
        key = { page -> request.entries[page].memoId },
        beyondViewportPageCount = GALLERY_REEL_SINGLE_PAGE_THRESHOLD,
        userScrollEnabled = activeZoomFraction <= GALLERY_REEL_SCROLL_LOCK_THRESHOLD,
    ) { page ->
        val entry = request.entries[page]
        LaunchedEffect(entry.memoId) { onMemoAccess(entry.memoId) }
        GalleryReelPage(
            memoId = entry.memoId,
            imageUrls = entry.imageUrls,
            isLaunchMemo = entry.memoId == launchMemoId,
            initialImageIndex = launchImageIndex,
            isActive = page == verticalPagerState.currentPage,
            chromeVisible = chromeVisible,
            onImageClick = onImageClick,
            onZoomFractionChanged = { zoomFraction ->
                if (page == verticalPagerState.currentPage) {
                    onActiveZoomFractionChanged(zoomFraction)
                }
            },
            onImagePageChanged = onActiveImagePageChanged,
        )
    }
}

@Composable
private fun GalleryReelSingleMemoPage(
    entry: GalleryReelEntry?,
    initialImageIndex: Int,
    chromeVisible: Boolean,
    onImageClick: () -> Unit,
    onActiveZoomFractionChanged: (Float) -> Unit,
    onActiveImagePageChanged: (memoId: String, currentPage: Int, pageCount: Int) -> Unit,
) {
    entry ?: return
    GalleryReelPage(
        memoId = entry.memoId,
        imageUrls = entry.imageUrls,
        isLaunchMemo = true,
        initialImageIndex = initialImageIndex,
        isActive = true,
        chromeVisible = chromeVisible,
        onImageClick = onImageClick,
        onZoomFractionChanged = onActiveZoomFractionChanged,
        onImagePageChanged = onActiveImagePageChanged,
    )
}

@Composable
private fun BoxScope.GalleryReelChrome(
    hazeState: HazeState,
    onTagClick: (String) -> Unit,
    activeMemoId: String,
    memo: com.lomo.app.feature.main.MemoUiModel?,
    memoChromeEnabled: Boolean,
    chromeVisibility: GalleryReelChromeVisibility,
    imageIndicatorState: GalleryReelActiveImageState?,
    onBackClick: () -> Unit,
    onShowMenu: ((MemoMenuSelection) -> Unit)?,
    onTodoClick: (com.lomo.domain.model.Memo, com.lomo.domain.model.markdown.MarkdownSourceSpan) -> Unit,
) {
    val showMenu =
        if (memo != null) {
            onShowMenu?.let { show ->
                {
                    show(
                        memoMenuSelection(
                            memo = memo.memo,
                            imageUrls = memo.imageUrls,
                        ),
                    )
                }
            }
        } else {
            null
        }
    val visibleImageIndicatorState =
        imageIndicatorState?.takeIf { indicatorState ->
            indicatorState.memoId == activeMemoId &&
                indicatorState.pageCount > GALLERY_REEL_SINGLE_PAGE_THRESHOLD
        }
    val indicatorViewState =
        visibleImageIndicatorState?.let {
            GalleryReelImageIndicatorState(
                currentPage = it.currentPage,
                pageCount = it.pageCount,
            )
        }

    val visible = chromeVisibility == GalleryReelChromeVisibility.Visible
    val motion = com.lomo.ui.theme.LocalLomoMotion.current
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(motion.component.defaultEffectsSpec()) +
            androidx.compose.animation.slideInVertically(motion.layout.defaultSpatialSpec()) { it },
        exit = androidx.compose.animation.fadeOut(motion.component.fastEffectsSpec()) +
            androidx.compose.animation.slideOutVertically(motion.layout.fastSpatialSpec()) { it },
        modifier = Modifier.align(Alignment.BottomCenter).zIndex(1f),
    ) {
        if ((memoChromeEnabled && memo != null) || indicatorViewState != null) {
            GalleryReelMemoOverlay(
                hazeState = hazeState,
                onTagClick = onTagClick,
                memo = memo,
                onTodoClick = onTodoClick,
                imageIndicator = indicatorViewState,
                showMemoDetails = memoChromeEnabled && memo != null,
            )
        }
    }
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(motion.component.defaultEffectsSpec()) +
            androidx.compose.animation.slideInVertically(motion.layout.defaultSpatialSpec()) { -it },
        exit = androidx.compose.animation.fadeOut(motion.component.fastEffectsSpec()) +
            androidx.compose.animation.slideOutVertically(motion.layout.fastSpatialSpec()) { -it },
        modifier = Modifier.align(Alignment.TopCenter).zIndex(2f),
    ) {
        GalleryReelTopBar(hazeState = hazeState, onClose = onBackClick, onShowMenu = showMenu)
    }
}

@Composable
private fun GalleryReelScreenEffects(
    request: GalleryReelRequest,
    viewerMode: GalleryReelMode,
    verticalPagerState: PagerState,
    chromeVisibility: GalleryReelChromeVisibility,
    activeMemoId: String,
    onActiveMemoIdChanged: (String) -> Unit,
    onChromeVisibilityChanged: (GalleryReelChromeVisibility) -> Unit,
    onActiveZoomFractionChanged: (Float) -> Unit,
    onBackClick: () -> Unit,
) {
    val latestChromeVisibility by rememberUpdatedState(chromeVisibility)
    val latestActiveMemoId by rememberUpdatedState(activeMemoId)

    LaunchedEffect(verticalPagerState, request.entries) {
        val anchoredIndex = request.entries.indexOfFirst { it.memoId == latestActiveMemoId }
        if (anchoredIndex >= 0 && anchoredIndex != verticalPagerState.currentPage) {
            verticalPagerState.scrollToPage(anchoredIndex)
        }
        snapshotFlow { verticalPagerState.currentPage }
            .collectLatest { page ->
                onActiveZoomFractionChanged(0f)
                request.entries.getOrNull(page)?.let { onActiveMemoIdChanged(it.memoId) }
                onChromeVisibilityChanged(nextChromeVisibilityOnPageChange(latestChromeVisibility))
            }
    }

    val requestMemoIds = remember(request.entries) { request.entries.map(GalleryReelEntry::memoId) }
    LaunchedEffect(requestMemoIds, viewerMode, activeMemoId) {
        when (
            val resolution =
                resolveGalleryReelActiveMemo(
                    viewerMode = viewerMode,
                    activeMemoId = activeMemoId,
                    requestMemoIds = requestMemoIds,
                )
        ) {
            GalleryReelActiveMemoResolution.KeepActiveMemo -> Unit

            GalleryReelActiveMemoResolution.PopRoute -> onBackClick()

            is GalleryReelActiveMemoResolution.UpdateActiveMemo -> {
                onActiveMemoIdChanged(resolution.memoId)
            }
        }
    }
}

@Composable
private fun GalleryReelPage(
    memoId: String,
    imageUrls: ImmutableList<String>,
    isLaunchMemo: Boolean,
    initialImageIndex: Int,
    isActive: Boolean,
    chromeVisible: Boolean,
    onImageClick: () -> Unit,
    onZoomFractionChanged: (Float) -> Unit,
    onImagePageChanged: (memoId: String, currentPage: Int, pageCount: Int) -> Unit,
) {
    if (imageUrls.isEmpty()) return

    val effectiveInitialImageIndex =
        if (isLaunchMemo) {
            initialImageIndex.coerceIn(0, imageUrls.lastIndex)
        } else {
            0
        }
    val pagerState =
        rememberPagerState(
            initialPage = effectiveInitialImageIndex,
            pageCount = { imageUrls.size },
        )
    var initialPageConsumed by rememberSaveable(memoId) {
        mutableStateOf(false)
    }
    var activeZoomFraction by remember { mutableFloatStateOf(0f) }

    // Route hydration can replace the parent's remembered state while this pager survives.
    // Long-lived collectors must publish into the current owner, not the initial closure.
    val currentOnImagePageChanged by rememberUpdatedState(onImagePageChanged)
    val currentOnZoomFractionChanged by rememberUpdatedState(onZoomFractionChanged)

    LaunchedEffect(isActive, memoId) {
        if (isActive) {
            val targetPage =
                if (!initialPageConsumed && isLaunchMemo) {
                    effectiveInitialImageIndex
                } else {
                    0
                }
            pagerState.scrollToPage(targetPage)
            initialPageConsumed = true
        }
    }
    LaunchedEffect(isActive, activeZoomFraction) {
        if (isActive) currentOnZoomFractionChanged(activeZoomFraction)
    }
    LaunchedEffect(isActive, pagerState, memoId, imageUrls.size) {
        if (isActive) {
            snapshotFlow { pagerState.currentPage }
                .collectLatest { currentPage ->
                    currentOnImagePageChanged(memoId, currentPage, imageUrls.size)
                }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            userScrollEnabled =
            imageUrls.size > GALLERY_REEL_SINGLE_PAGE_THRESHOLD &&
                activeZoomFraction <= GALLERY_REEL_SCROLL_LOCK_THRESHOLD,
        ) { imageIndex ->
            val url = imageUrls[imageIndex]
            if (url.isVideoAttachment()) {
                val activeVideo = isActive && imageIndex == pagerState.currentPage
                if (activeVideo) {
                    LaunchedEffect(url) { activeZoomFraction = 0f }
                    MemoVideoTile(
                        source = url,
                        modifier = Modifier.fillMaxSize(),
                        reel = ReelChrome(chromeVisible, onImageClick),
                    )
                } else {
                    MemoVideoPoster(url, Modifier.fillMaxSize(), showDurationBadge = false)
                }
                return@HorizontalPager
            }
            GalleryReelImage(
                memoId = memoId,
                imageUrl = imageUrls[imageIndex],
                imageIndex = imageIndex,
                isInitiallyShared = isLaunchMemo && imageIndex == effectiveInitialImageIndex,
                onClick = onImageClick,
                onZoomFractionChanged = { zoomFraction ->
                    if (imageIndex == pagerState.currentPage) {
                        activeZoomFraction = zoomFraction
                    }
                },
            )
        }
    }
}

@Composable
private fun GalleryReelImage(
    memoId: String,
    imageUrl: String,
    imageIndex: Int,
    isInitiallyShared: Boolean,
    onClick: () -> Unit,
    onZoomFractionChanged: (Float) -> Unit,
) {
    val zoomableState = rememberZoomableState(zoomSpec = ZoomSpec(maxZoomFactor = GALLERY_REEL_MAX_ZOOM_FACTOR))
    val zoomableImageState = rememberZoomableImageState(zoomableState)
    val zoomFraction = zoomableState.zoomFraction ?: 0f
    val canPanImage = zoomFraction > GALLERY_REEL_SCROLL_LOCK_THRESHOLD

    LaunchedEffect(zoomFraction) {
        onZoomFractionChanged(zoomFraction)
    }

    val tapInteractions = rememberImageChromeTapInteractions(onTap = onClick)

    ZoomableAsyncImage(
        model = imageUrl,
        contentDescription = stringResource(R.string.cd_image_viewer_fullscreen),
        gestures = EnabledZoomGestures(zoom = true, pan = canPanImage),
        modifier =
        Modifier
            .fillMaxSize()
            .semantics {
                onClick {
                    onClick()
                    true
                }
            }
            .then(
                if (isInitiallyShared) {
                    Modifier.rememberGalleryReelSharedElementModifier(
                        memoId = memoId,
                        imageIndex = imageIndex,
                    )
                } else {
                    Modifier
                },
            ),
        state = zoomableImageState,
        contentScale = ContentScale.Fit,
        interactionSource = tapInteractions,
        onClick = null,
    )
}

@Composable
private fun Modifier.rememberGalleryReelSharedElementModifier(memoId: String, imageIndex: Int): Modifier {
    val sharedTransitionScope = com.lomo.ui.util.LocalSharedTransitionScope.current
    val animatedVisibilityScope = com.lomo.ui.util.LocalAnimatedVisibilityScope.current

    @OptIn(ExperimentalSharedTransitionApi::class)
    return if (sharedTransitionScope != null && animatedVisibilityScope != null) {
        with(sharedTransitionScope) {
            sharedElement(
                rememberSharedContentState(key = gallerySharedElementKey(memoId, imageIndex)),
                animatedVisibilityScope = animatedVisibilityScope,
            )
        }
    } else {
        this
    }
}
