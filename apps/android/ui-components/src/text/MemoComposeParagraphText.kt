package com.lomo.ui.text

import android.graphics.Typeface
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import kotlin.math.ceil

@Composable
internal fun MemoComposeParagraphText(
    text: AnnotatedString,
    style: TextStyle,
    maxLines: Int,
    overflow: TextOverflow,
    selectable: Boolean,
    selectionHighlightColor: Color,
    defaultLinkColor: Color,
    modifier: Modifier = Modifier,
    blockKey: Any? = null,
    selectionRegistrar: MemoTextSelectionRegistrar? = null,
    onTapFeedback: (() -> Unit)? = null,
    onBodyClick: (() -> Unit)? = null,
    onDoubleClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val openLink = memoLinkOpener()
    val pressHost = LocalMemoTextPressFeedback.current
    val pressTarget = remember { MemoTextPressTarget() }
    val scope = selectionRegistrar
    val resolvedBlockKey = remember(blockKey) { blockKey ?: Any() }
    val typefaceLookup = rememberMemoSpanTypefaceLookup(text, style)
    val customTypeface =
        typefaceLookup(
            style.fontFamily,
            style.fontWeight ?: FontWeight.Normal,
            style.fontStyle ?: FontStyle.Normal,
        )
    // Read scope.selection here (inside the composable) so the snapshot system propagates
    // changes to this paragraph block even when its own `rangeForBlock` would return null.
    val scopeHasSelection = scope?.hasSelection == true
    val resources = rememberMemoParagraphMeasureResources(
        text = text,
        style = style,
        maxLines = maxLines,
        overflow = overflow,
        defaultLinkColor = defaultLinkColor,
        customTypeface = customTypeface,
        typefaceLookup = typefaceLookup,
    )
    val layoutSlot = remember { MemoParagraphLayoutSlot() }
    val bindings = rememberMemoParagraphScopeBindings(
        scope = scope,
        blockKey = resolvedBlockKey,
        selectable = selectable,
        layoutSlot = layoutSlot,
        text = text.text,
    )
    val currentCallbacks = rememberUpdatedState(
        MemoParagraphCallbacks(
            onSelectionChange = bindings.onSelectionChange,
            clearScopeSelection = { scope?.clear() },
            onOpenLink = openLink,
            onPress = { position ->
                pressHost?.let { host -> pressTarget.press(this, host, position) }
            },
            onTapFeedback = onTapFeedback,
            onBodyClick = onBodyClick,
            onDoubleClick = onDoubleClick,
            onLongClick = onLongClick,
        ),
    )

    Layout(
        modifier = modifier
            .semantics {
                this.text = AnnotatedString(text.text)
                if (resources.engine.linkRanges.isNotEmpty()) {
                    customActions = resources.engine.linkRanges.map { range ->
                        CustomAccessibilityAction(text.text.substring(range.start, range.end)) {
                            currentCallbacks.value.onOpenLink(range.item)
                            true
                        }
                    }
                }
            }
            .onGloballyPositioned { coordinates ->
                pressTarget.coordinates = coordinates
                bindings.onCoordinatesChanged(coordinates)
            }
            .memoParagraphPointerInput(
                selectable = selectable,
                selectionState = bindings.selectionState,
                layoutSlot = layoutSlot,
                scopeHasSelection = scopeHasSelection,
                callbacks = currentCallbacks,
            )
            .drawBehind {
                val active = layoutSlot.active ?: return@drawBehind
                drawMemoTextLayout(
                    text = text.text,
                    layout = active.layout,
                    drawPlan = active.drawPlan,
                    measurer = active.measurer,
                    baseLetterSpacingPx = active.baseLetterSpacingPx,
                    selectionState = bindings.selectionState,
                    selectionHighlightColor = selectionHighlightColor,
                )
            },
        measurePolicy = { _, constraints ->
            val maxWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth.toFloat() else Float.MAX_VALUE
            val active = layoutSlot.resolve(resources, maxWidthPx, constraints.maxHeight)
            val width = if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                ceil(active.layout.lines.maxOfOrNull(MemoTextLine::visualWidthPx) ?: 0f)
                    .toInt()
                    .coerceIn(constraints.minWidth, constraints.maxWidth)
            }
            val height = ceil(active.layout.heightPx.coerceAtLeast(resources.engine.lineMetrics.lineHeightPx))
                .toInt()
                .coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(width, height) {}
        },
    )
}

@Composable
private fun memoLinkOpener(): (LinkAnnotation) -> Unit {
    val uriHandler = LocalUriHandler.current
    val open = LocalMemoTextActions.current?.open
    return { link ->
        when (link) {
            is LinkAnnotation.Clickable -> open?.invoke(link.tag)

            is LinkAnnotation.Url -> try {
                uriHandler.openUri(link.url)
            } catch (failure: IllegalArgumentException) {
                android.util.Log.w("MemoLink", "No handler for this link", failure)
            }
        }
    }
}

private data class MemoParagraphScopeBindings(
    val selectionState: MemoTextSelectionState,
    val onSelectionChange: (MemoTextSelectionState) -> Unit,
    val onCoordinatesChanged: (LayoutCoordinates) -> Unit,
)

@Composable
private fun rememberMemoParagraphScopeBindings(
    scope: MemoTextSelectionRegistrar?,
    blockKey: Any,
    selectable: Boolean,
    layoutSlot: MemoParagraphLayoutSlot,
    text: String,
): MemoParagraphScopeBindings {
    val currentScope by rememberUpdatedState(scope)
    if (scope != null && selectable) {
        DisposableEffect(scope, blockKey) {
            onDispose { scope.unregister(blockKey) }
        }
    }
    val selectionRange = if (scope != null && selectable) scope.rangeForBlock(blockKey) else null
    val selectionState = if (selectionRange != null) {
        MemoTextSelectionState(anchorOffset = selectionRange.first, focusOffset = selectionRange.last + 1)
    } else {
        MemoTextSelectionState.None
    }
    val onSelectionChange: (MemoTextSelectionState) -> Unit =
        remember(scope, blockKey, text) {
            change@{ next ->
                val activeScope = currentScope ?: return@change
                val range = next.selectedRange
                if (range == null) activeScope.clear() else activeScope.beginSelection(blockKey, range)
            }
        }
    val registrationSlot = remember(scope, blockKey, selectable) { arrayOfNulls<Any>(2) }
    val onCoordinatesChanged: (LayoutCoordinates) -> Unit =
        remember(scope, blockKey, layoutSlot, text, selectable, registrationSlot) {
            coords@{ coordinates ->
                val activeScope = currentScope ?: return@coords
                val active = layoutSlot.active ?: return@coords
                if (!selectable) return@coords
                if (registrationSlot[0] === coordinates && registrationSlot[1] === active) {
                    return@coords
                }
                registrationSlot[0] = coordinates
                registrationSlot[1] = active
                activeScope.register(
                    MemoTextSelectionScopeBlock(
                        key = blockKey,
                        text = text,
                        coordinates = coordinates,
                        layout = active.layout,
                        measurer = active.measurer,
                        baseLetterSpacingPx = active.baseLetterSpacingPx,
                    ),
                )
            }
        }
    return MemoParagraphScopeBindings(
        selectionState = selectionState,
        onSelectionChange = onSelectionChange,
        onCoordinatesChanged = onCoordinatesChanged,
    )
}

private class MemoParagraphTextInput(
    val text: AnnotatedString,
    val style: TextStyle,
    val maxLines: Int,
    val overflow: TextOverflow,
    val density: Density,
    val fontSizePx: Float,
)

private class MemoParagraphFontResources(
    val customTypeface: Typeface?,
    val typefaceLookup: MemoSpanTypefaceResolver,
    val baseTypeface: Typeface?,
    val metricSpanRuns: List<SpanPaintRun>,
    val resolvedSpanFonts: List<Typeface?>,
)

private class MemoParagraphEngineResources(
    val measurer: MemoTextMeasurer,
    val engine: MemoTextLayoutEngine,
    val lineMetrics: MemoLineMetrics,
    val baseLetterSpacingPx: Float,
    val linkRanges: List<AnnotatedString.Range<LinkAnnotation>>,
    val linkStyles: List<MemoUrlVisualStyle>,
    val protectedRanges: List<MemoTextProtectedRange>,
)

private class MemoParagraphMeasureResources(
    val input: MemoParagraphTextInput,
    val fonts: MemoParagraphFontResources,
    val engine: MemoParagraphEngineResources,
)

@Composable
private fun rememberMemoParagraphMeasureResources(
    text: AnnotatedString,
    style: TextStyle,
    maxLines: Int,
    overflow: TextOverflow,
    defaultLinkColor: Color,
    customTypeface: Typeface?,
    typefaceLookup: MemoSpanTypefaceResolver,
): MemoParagraphMeasureResources {
    val density = LocalDensity.current
    return remember(
        text,
        style,
        maxLines,
        overflow,
        defaultLinkColor,
        density,
        customTypeface,
        typefaceLookup,
    ) {
        val textPaint = style.toBaseTextPaint(density, customTypeface, typefaceLookup)
        val fontSizePx = style.resolveFontSizePx(density)
        val measurer = if (text.spanStyles.isEmpty()) {
            AndroidMemoTextMeasurer(textPaint)
        } else {
            AnnotatedMemoTextMeasurer(
                annotatedText = text,
                baseStyle = style,
                density = density,
                basePaint = textPaint,
                customTypeface = customTypeface,
                typefaceResolver = typefaceLookup,
            )
        }
        val metricRuns = (measurer as? AnnotatedMemoTextMeasurer)?.metricRuns.orEmpty()
        val linkRanges = text.getLinkAnnotations(0, text.length)
        MemoParagraphMeasureResources(
            input = MemoParagraphTextInput(
                text = text,
                style = style,
                maxLines = maxLines,
                overflow = overflow,
                density = density,
                fontSizePx = fontSizePx,
            ),
            fonts = MemoParagraphFontResources(
                customTypeface = customTypeface,
                typefaceLookup = typefaceLookup,
                baseTypeface = textPaint.typeface,
                metricSpanRuns = metricRuns,
                resolvedSpanFonts = metricRuns.map { run ->
                    val key = run.key
                    typefaceLookup(key.fontFamily, key.fontWeight, key.fontStyle)
                },
            ),
            engine = MemoParagraphEngineResources(
                measurer = measurer,
                engine = MemoTextLayoutEngine(measurer),
                lineMetrics = style.resolveLineMetrics(density, textPaint),
                baseLetterSpacingPx = style.resolveMemoLetterSpacingPx(density),
                linkRanges = linkRanges,
                linkStyles = text.linkVisualStyles(linkRanges, defaultLinkColor),
                protectedRanges = linkRanges.map { MemoTextProtectedRange(it.start, it.end) },
            ),
        )
    }
}

private class MemoParagraphLayoutSlot {
    private var lastResources: MemoParagraphMeasureResources? = null
    private var lastMaxWidthPx: Float = Float.NaN
    private var lastMaxHeightPx: Int = -1
    var active: MemoComposeParagraphLayout? = null
        private set

    fun resolve(
        resources: MemoParagraphMeasureResources,
        maxWidthPx: Float,
        maxHeightPx: Int,
    ): MemoComposeParagraphLayout {
        val current = active
        if (current != null &&
            lastResources === resources &&
            lastMaxWidthPx == maxWidthPx &&
            lastMaxHeightPx == maxHeightPx
        ) {
            return current
        }
        val effectiveMaxLines = resolveMemoTextLayoutMaxLines(
            requestedMaxLines = resources.input.maxLines,
            maxHeightPx = maxHeightPx,
            lineHeightPx = resources.engine.lineMetrics.lineHeightPx,
        )
        val input = MemoTextLayoutInput(
            text = resources.input.text.text,
            maxWidthPx = maxWidthPx,
            fontSizePx = resources.input.fontSizePx,
            baseLetterSpacingPx = resources.engine.baseLetterSpacingPx,
            maxLines = effectiveMaxLines,
            lineHeightPx = resources.engine.lineMetrics.lineHeightPx,
            baselinePx = resources.engine.lineMetrics.baselinePx,
            protectedRanges = resources.engine.protectedRanges,
            ellipsizeLastVisibleLine =
            resources.input.overflow == TextOverflow.Ellipsis || effectiveMaxLines < resources.input.maxLines,
        )
        val cacheKey = MemoTextGlobalLayoutCacheKey(
            inputKey = input.toMemoTextLayoutCacheKey(),
            baseTypeface = resources.fonts.baseTypeface,
            metricSpanRuns = resources.fonts.metricSpanRuns,
            resolvedSpanFonts = resources.fonts.resolvedSpanFonts,
        )
        val layout = MemoTextLayoutCache.get(cacheKey) ?: resources.engine.engine.layout(input).also {
            MemoTextLayoutCache.put(cacheKey, it)
        }
        val drawPlanKey = MemoTextGlobalDrawPlanCacheKey(
            layoutKey = cacheKey,
            spanStyles = resources.input.text.spanStyles,
            linkStyles = resources.engine.linkStyles,
            baseStyle = resources.input.style,
            density = resources.input.density.density,
            fontScale = resources.input.density.fontScale,
            customTypeface = resources.fonts.customTypeface,
        )
        val drawPlan = MemoTextDrawPlanCache.get(drawPlanKey) ?: buildMemoTextDrawPlan(
            annotatedText = resources.input.text,
            layout = layout,
            measurer = resources.engine.measurer,
            baseLetterSpacingPx = resources.engine.baseLetterSpacingPx,
            linkStyles = resources.engine.linkStyles,
            paintContext = MemoGlyphPaintContext(
                baseStyle = resources.input.style,
                annotatedText = resources.input.text,
                linkStyles = resources.engine.linkStyles,
                density = resources.input.density,
                baseLetterSpacingPx = resources.engine.baseLetterSpacingPx,
                customTypeface = resources.fonts.customTypeface,
                typefaceResolver = resources.fonts.typefaceLookup,
            ),
        ).also { builtPlan ->
            MemoTextDrawPlanCache.put(drawPlanKey, builtPlan)
        }
        return MemoComposeParagraphLayout(
            layout = layout,
            drawPlan = drawPlan,
            measurer = resources.engine.measurer,
            lineMetrics = resources.engine.lineMetrics,
            baseLetterSpacingPx = resources.engine.baseLetterSpacingPx,
            linkRanges = resources.engine.linkRanges,
        ).also { built ->
            lastResources = resources
            lastMaxWidthPx = maxWidthPx
            lastMaxHeightPx = maxHeightPx
            active = built
        }
    }
}

@Composable
private fun rememberMemoSpanTypefaceLookup(text: AnnotatedString, style: TextStyle): MemoSpanTypefaceResolver {
    val resolver = LocalFontFamilyResolver.current
    val fontSynthesis = style.fontSynthesis ?: FontSynthesis.All
    val keys = remember(text, style) { collectMemoSpanTypefaceKeys(text, style) }
    val resolvedStates = remember(keys, resolver, fontSynthesis) {
        keys.associateWith { key ->
            resolver.resolve(
                fontFamily = key.fontFamily,
                fontWeight = key.fontWeight,
                fontStyle = key.fontStyle,
                fontSynthesis = fontSynthesis,
            )
        }
    }
    return if (resolvedStates.size == 1) {
        val (onlyKey, onlyState) = resolvedStates.entries.first()
        val onlyTypeface = onlyState.value as? Typeface
        remember(onlyKey, onlyTypeface) {
            { fontFamily, fontWeight, fontStyle ->
                if (onlyKey.fontFamily == fontFamily &&
                    onlyKey.fontWeight == fontWeight &&
                    onlyKey.fontStyle == fontStyle
                ) {
                    onlyTypeface
                } else {
                    null
                }
            }
        }
    } else {
        val lookupState =
            remember(resolvedStates) {
                androidx.compose.runtime.derivedStateOf {
                    val map = resolvedStates.mapValues { (_, state) -> state.value as? Typeface }
                    val lookup: MemoSpanTypefaceResolver = { fontFamily, fontWeight, fontStyle ->
                        map[MemoSpanTypefaceKey(fontFamily, fontWeight, fontStyle)]
                    }
                    lookup
                }
            }
        lookupState.value
    }
}

/** Interaction handlers for one memo paragraph's pointer input. */
private data class MemoParagraphCallbacks(
    val onPress: suspend androidx.compose.foundation.gestures.PressGestureScope.(Offset) -> Unit,
    val onSelectionChange: (MemoTextSelectionState) -> Unit,
    val clearScopeSelection: () -> Unit,
    val onOpenLink: (LinkAnnotation) -> Unit,
    val onTapFeedback: (() -> Unit)?,
    val onBodyClick: (() -> Unit)?,
    val onDoubleClick: (() -> Unit)?,
    val onLongClick: (() -> Unit)?,
)

private fun MemoParagraphCallbacks.clearSelection(state: MemoTextSelectionState) {
    if (state.hasSelection) onSelectionChange(state.clear()) else clearScopeSelection()
}

private fun Modifier.memoParagraphPointerInput(
    selectable: Boolean,
    selectionState: MemoTextSelectionState,
    layoutSlot: MemoParagraphLayoutSlot,
    scopeHasSelection: Boolean,
    callbacks: androidx.compose.runtime.State<MemoParagraphCallbacks>,
): Modifier = pointerInput(
    layoutSlot,
    selectable,
    selectionState,
    scopeHasSelection,
    callbacks.value.onDoubleClick != null,
) {
    detectTapGestures(
        onPress = { position ->
            if (!selectionState.hasSelection && !scopeHasSelection) {
                callbacks.value.onTapFeedback?.invoke()
                callbacks.value.onPress(this, position)
            }
        },
        onTap = { position ->
            val paragraphLayout = layoutSlot.active ?: return@detectTapGestures
            val offset = paragraphLayout.offsetForPosition(position)
            val link = paragraphLayout.linkRanges.firstOrNull { range -> offset in range.start until range.end }?.item
            val outcome =
                resolveMemoParagraphTapOutcome(
                    link = link,
                    paragraphHasSelection = selectionState.hasSelection,
                    scopeHasSelection = scopeHasSelection,
                )
            val activeCallbacks = callbacks.value
            when (outcome) {
                is MemoParagraphTapOutcome.OpenLink -> activeCallbacks.onOpenLink(outcome.link)
                MemoParagraphTapOutcome.ClearSelection -> activeCallbacks.clearSelection(selectionState)
                MemoParagraphTapOutcome.InvokeBodyClick -> activeCallbacks.onBodyClick?.invoke()
                MemoParagraphTapOutcome.Ignore -> Unit
            }
        },
        onDoubleTap =
        callbacks.value.onDoubleClick?.let {
            { _: Offset ->
                val outcome =
                    resolveMemoParagraphDoubleTapOutcome(
                        hasDoubleClickHandler = true,
                        paragraphHasSelection = selectionState.hasSelection,
                        scopeHasSelection = scopeHasSelection,
                    )
                when (outcome) {
                    is MemoParagraphDoubleTapOutcome.OpenEditor -> {
                        val activeCallbacks = callbacks.value
                        if (outcome.clearSelectionFirst) activeCallbacks.clearSelection(selectionState)
                        activeCallbacks.onDoubleClick?.invoke()
                    }

                    MemoParagraphDoubleTapOutcome.Ignore -> Unit
                }
            }
        },
        onLongPress = { position ->
            val paragraphLayout = layoutSlot.active ?: return@detectTapGestures
            if (selectable) {
                val offset = paragraphLayout.offsetForPosition(position)
                val range = paragraphLayout.layout.selectionRangeAtOffset(offset)
                callbacks.value.onSelectionChange(
                    MemoTextSelectionState(
                        anchorOffset = range.first,
                        focusOffset = range.last + 1,
                    ),
                )
            } else {
                callbacks.value.onLongClick?.invoke()
            }
        },
    )
}

internal class MemoComposeParagraphLayout(
    val layout: MemoTextLayout,
    val drawPlan: MemoTextDrawPlan,
    val measurer: MemoTextMeasurer,
    val lineMetrics: MemoLineMetrics,
    val baseLetterSpacingPx: Float,
    val linkRanges: List<AnnotatedString.Range<LinkAnnotation>>,
) {
    fun offsetForPosition(position: Offset): Int = layout.offsetForPosition(position, measurer, baseLetterSpacingPx)

    fun positionForOffset(offset: Int): Offset = layout.positionForOffset(offset, measurer, baseLetterSpacingPx)
}
