package com.lomo.app.feature.gallery

import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
import com.lomo.app.feature.main.MemoUiModel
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
import kotlinx.coroutines.flow.collectLatest
import me.saket.telephoto.zoomable.EnabledZoomGestures
import me.saket.telephoto.zoomable.ZoomSpec
import me.saket.telephoto.zoomable.coil.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.rememberZoomableState
import kotlin.math.abs

private const val GALLERY_REEL_SCROLL_LOCK_THRESHOLD = 0.01f
private const val GALLERY_REEL_MAX_ZOOM_FACTOR = 5f
private const val GALLERY_REEL_SINGLE_PAGE_THRESHOLD = 1
private const val REEL_PAGE_SCALE_DELTA = 0.06f

private val GalleryReelBackgroundBlur = HazeBlurStyle {
    blurRadius(24.dp)
    noiseFactor(0f)
    backgroundColor(Color.Black)
    colorEffects(listOf(HazeColorEffect.tint(Color.Black.copy(alpha = 0.4f))))
    fallbackColorEffect(HazeColorEffect.tint(Color.Black.copy(alpha = 0.4f)))
}

private data class ReelControls(
    val memo: MemoUiModel?,
    val haze: HazeState?,
    val indicator: GalleryReelImageIndicatorState?,
)

@Composable
fun GalleryReelScreen(
    onTagClick: (String) -> Unit,
    request: GalleryReelRequest,
    onBackClick: () -> Unit,
    onTodoClick: (com.lomo.domain.model.Memo, com.lomo.domain.model.markdown.MarkdownSourceSpan) -> Unit,
    modifier: Modifier = Modifier,
    viewerMode: GalleryReelMode = GalleryReelMode.Gallery,
    memoChromeEnabled: Boolean = true,
    onMemoAccess: (String) -> Unit = {},
    onShowMenu: ((MemoMenuSelection) -> Unit)? = null,
    memoDetail: @Composable (String) -> MemoUiModel?,
) {
    Box(
        modifier =
        modifier
            .fillMaxSize()
            .background(Color.Black)
            .benchmarkAnchorRoot(BenchmarkAnchorContract.GALLERY_REEL_ROOT),
    ) {
        if (request.entries.isEmpty()) {
            LaunchedEffect(Unit) { onBackClick() }
            return@Box
        }
        GalleryReelImmersiveSystemBars()
        val initial = request.initialMemoIndex.coerceIn(request.entries.indices)
        val launchMemoId = rememberSaveable { request.entries[initial].memoId }
        val launchImageIndex = rememberSaveable { request.initialImageIndex }
        var chrome by rememberSaveable { mutableStateOf(GalleryReelChromeVisibility.Visible) }
        var zoomed by remember { mutableStateOf(false) }
        val pager = rememberPagerState(initialPage = initial) { request.entries.size }
        var activeId by rememberSaveable { mutableStateOf(launchMemoId) }
        val entries by rememberUpdatedState(request.entries)
        LaunchedEffect(pager) {
            snapshotFlow { pager.settledPage }.collectLatest { index ->
                entries.getOrNull(index)?.let { activeId = it.memoId }
            }
        }
        val ids = remember(request.entries) { request.entries.map(GalleryReelEntry::memoId) }
        LaunchedEffect(ids, viewerMode, activeId) {
            when (val resolution = resolveGalleryReelActiveMemo(viewerMode, activeId, ids)) {
                GalleryReelActiveMemoResolution.KeepActiveMemo -> Unit
                GalleryReelActiveMemoResolution.PopRoute -> onBackClick()
                is GalleryReelActiveMemoResolution.UpdateActiveMemo -> activeId = resolution.memoId
            }
        }
        // Neighbours preload their own media and memo, but only the settled page owns the fixed bars.
        var controls by remember { mutableStateOf(ReelControls(null, null, null)) }
        VerticalPager(
            state = pager,
            modifier = Modifier.fillMaxSize(),
            key = { page -> request.entries[page].memoId },
            beyondViewportPageCount = if (viewerMode.allowsMemoPaging) 1 else 0,
            userScrollEnabled = viewerMode.allowsMemoPaging && !zoomed,
        ) { page ->
            val entry = request.entries[page]
            val active by remember(pager, page) { derivedStateOf { pager.currentPage == page } }
            if (viewerMode.allowsMemoPaging) {
                LaunchedEffect(entry.memoId) { onMemoAccess(entry.memoId) }
            }
            val memo = memoDetail(entry.memoId)?.takeIf { it.memo.id == entry.memoId }
            val settled = entry.memoId == activeId
            GalleryReelPage(
                entry = entry,
                initialImageIndex = if (entry.memoId == launchMemoId) launchImageIndex else 0,
                isLaunchMemo = entry.memoId == launchMemoId,
                isActive = active,
                chromeVisible = chrome == GalleryReelChromeVisibility.Visible,
                onImageClick = { chrome = toggleGalleryReelChromeVisibility(chrome) },
                onZoomedChanged = { if (active) zoomed = it },
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    val distance = abs(pager.currentPage - page + pager.currentPageOffsetFraction).coerceAtMost(1f)
                    val scale = 1f - distance * REEL_PAGE_SCALE_DELTA
                    scaleX = scale
                    scaleY = scale
                },
            ) { haze, indicator ->
                if (settled) {
                    SideEffect { controls = ReelControls(memo, haze, indicator) }
                }
            }
        }
        GalleryReelChrome(
            hazeState = controls.haze,
            onTagClick = onTagClick,
            memo = controls.memo,
            memoChromeEnabled = memoChromeEnabled,
            chromeVisibility = chrome,
            indicatorViewState = controls.indicator,
            onBackClick = onBackClick,
            onShowMenu = onShowMenu,
            onTodoClick = onTodoClick,
        )
    }
}

@Composable
private fun GalleryReelBackground(imageUrl: String) {
    val context = LocalContext.current
    val model = remember(imageUrl, context) { galleryBackgroundImageRequest(context, imageUrl) }
    RetainedAsyncImage(
        model = model,
        retentionKey = imageUrl,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .fillMaxSize()
            .hazeBlur(input = HazeInput.Content, style = GalleryReelBackgroundBlur),
    )
}

@Composable
private fun BoxScope.GalleryReelChrome(
    hazeState: HazeState?,
    onTagClick: (String) -> Unit,
    memo: MemoUiModel?,
    memoChromeEnabled: Boolean,
    chromeVisibility: GalleryReelChromeVisibility,
    indicatorViewState: GalleryReelImageIndicatorState?,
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
    val visible = chromeVisibility == GalleryReelChromeVisibility.Visible
    val motion = com.lomo.ui.theme.LocalLomoMotion.current
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(motion.component.defaultEffectsSpec()),
        exit = androidx.compose.animation.fadeOut(motion.component.fastEffectsSpec()),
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
        enter = androidx.compose.animation.fadeIn(motion.component.defaultEffectsSpec()),
        exit = androidx.compose.animation.fadeOut(motion.component.fastEffectsSpec()),
        modifier = Modifier.align(Alignment.TopCenter).zIndex(2f),
    ) {
        GalleryReelTopBar(hazeState = hazeState, onClose = onBackClick, onShowMenu = showMenu)
    }
}

@Composable
private fun GalleryReelPage(
    entry: GalleryReelEntry,
    initialImageIndex: Int,
    isLaunchMemo: Boolean,
    isActive: Boolean,
    chromeVisible: Boolean,
    onImageClick: () -> Unit,
    onZoomedChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    publishControls: @Composable (HazeState?, GalleryReelImageIndicatorState?) -> Unit,
) {
    val imageUrls = entry.imageUrls
    if (imageUrls.isEmpty()) return
    val effectiveInitialImageIndex = initialImageIndex.coerceIn(imageUrls.indices)
    val pagerState = rememberPagerState(initialPage = effectiveInitialImageIndex) { imageUrls.size }
    val currentPage = pagerState.currentPage.coerceIn(imageUrls.indices)
    val isVideo = imageUrls[currentPage].isVideoAttachment()
    val haze = rememberHazeState()
    var isActiveZoomed by remember(currentPage, isVideo) { mutableStateOf(false) }
    LaunchedEffect(isActive, isActiveZoomed) {
        if (isActive) onZoomedChanged(isActiveZoomed)
    }
    Box(modifier = modifier.background(Color.Black)) {
        // A hardware video SurfaceView cannot be captured by haze.
        val imageLayer = if (isVideo) Modifier else Modifier.hazeSource(haze)
        HorizontalPager(
            state = pagerState,
            modifier = imageLayer.fillMaxSize(),
            userScrollEnabled = imageUrls.size > GALLERY_REEL_SINGLE_PAGE_THRESHOLD && !isActiveZoomed,
        ) { imageIndex ->
            val url = imageUrls[imageIndex]
            if (url.isVideoAttachment()) {
                val activeVideo = isActive && imageIndex == pagerState.currentPage
                if (activeVideo) {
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
            Box(Modifier.fillMaxSize()) {
                GalleryReelBackground(url)
                GalleryReelImage(
                    memoId = entry.memoId,
                    imageUrl = imageUrls[imageIndex],
                    imageIndex = imageIndex,
                    isInitiallyShared = isLaunchMemo && imageIndex == effectiveInitialImageIndex,
                    onClick = onImageClick,
                    onZoomedChanged = { zoomed ->
                        if (imageIndex == pagerState.currentPage) {
                            isActiveZoomed = zoomed
                        }
                    },
                )
            }
        }
        val indicator = if (imageUrls.size > GALLERY_REEL_SINGLE_PAGE_THRESHOLD) {
            GalleryReelImageIndicatorState(currentPage, imageUrls.size)
        } else {
            null
        }
        publishControls(haze.takeUnless { isVideo }, indicator)
    }
}

@Composable
private fun GalleryReelImage(
    memoId: String,
    imageUrl: String,
    imageIndex: Int,
    isInitiallyShared: Boolean,
    onClick: () -> Unit,
    onZoomedChanged: (Boolean) -> Unit,
) {
    val zoomableState = rememberZoomableState(zoomSpec = ZoomSpec(maxZoomFactor = GALLERY_REEL_MAX_ZOOM_FACTOR))
    val zoomableImageState = rememberZoomableImageState(zoomableState)
    val isZoomed by remember(zoomableState) {
        androidx.compose.runtime.derivedStateOf {
            (zoomableState.zoomFraction ?: 0f) > GALLERY_REEL_SCROLL_LOCK_THRESHOLD
        }
    }
    val currentOnZoomedChanged by rememberUpdatedState(onZoomedChanged)

    LaunchedEffect(isZoomed) {
        currentOnZoomedChanged(isZoomed)
    }

    val tapInteractions = rememberImageChromeTapInteractions(onTap = onClick)

    ZoomableAsyncImage(
        model = imageUrl,
        contentDescription = stringResource(R.string.cd_image_viewer_fullscreen),
        gestures = EnabledZoomGestures(zoom = true, pan = isZoomed),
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
