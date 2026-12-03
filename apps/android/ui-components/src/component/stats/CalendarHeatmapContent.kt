package com.lomo.ui.component.stats

import android.graphics.Paint
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.calendar_heatmap_memo_count
import com.lomo.ui.generated.resources.calendar_heatmap_year_format
import com.lomo.ui.theme.LocalLomoMotion
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private const val YEAR_GRADIENT_SOLID_STOP = 0.7f

@Composable
internal fun HeatmapInteractiveContent(
    window: CalendarHeatmapWindow,
    colors: HeatmapColors,
    textPaint: Paint,
    density: androidx.compose.ui.unit.Density,
    listState: LazyListState,
    selectedDate: LocalDate?,
    popupOffset: Offset,
    thresholds: CalendarHeatmapThresholds,
    memoCountByDate: ImmutableMap<LocalDate, Int>,
    dateFormatter: DateTimeFormatter,
    onSelect: (HeatmapCellHit, Offset) -> Unit,
    onClearSelection: () -> Unit,
    onLongPress: (LocalDate) -> Unit,
    onDismissPopup: () -> Unit,
    modifier: Modifier = Modifier,
    yearBackgroundColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
) {
    val visibleYear by remember(window.years, listState) {
        derivedStateOf { window.years[listState.firstVisibleItemIndex.coerceAtMost(window.years.lastIndex)].year }
    }
    val scope = rememberCoroutineScope()
    var showYears by remember { mutableStateOf(false) }
    Box(modifier = modifier.fillMaxWidth()) {
        LazyRow(state = listState, modifier = Modifier.fillMaxWidth()) {
            itemsIndexed(window.years, key = { _, year -> year.year }) { index, year ->
                val layout = rememberHeatmapLayout(density, year, window.today, memoCountByDate)
                HeatmapYearCanvas(
                    layout = layout,
                    colors = colors,
                    textPaint = textPaint,
                    density = density,
                    selectedDate = selectedDate,
                    thresholds = thresholds,
                    onSelect = { hit ->
                        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                        if (item != null) {
                            onSelect(hit, heatmapPopupOffset(layout, hit, -item.offset.toFloat()))
                        }
                    },
                    onClearSelection = onClearSelection,
                    onLongPress = onLongPress,
                )
            }
        }
        val yearText = stringResource(Res.string.calendar_heatmap_year_format, visibleYear)
        Box(modifier = Modifier.align(Alignment.TopStart)) {
            Text(
                text = yearText,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .width(56.dp)
                    .height(StatsChartTokens.CalendarMonthLabelHeight)
                    .background(
                        brush = Brush.horizontalGradient(
                            0.0f to yearBackgroundColor,
                            YEAR_GRADIENT_SOLID_STOP to yearBackgroundColor,
                            1.0f to Color.Transparent,
                        ),
                    )
                    .clickable { showYears = true },
            )
            DropdownMenu(expanded = showYears, onDismissRequest = { showYears = false }) {
                for (index in window.years.indices.reversed()) {
                    val year = window.years[index].year
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.calendar_heatmap_year_format, year)) },
                        onClick = {
                            showYears = false
                            onClearSelection()
                            scope.launch { listState.scrollToItem(index) }
                        },
                    )
                }
            }
        }
        HeatmapSelectionPopup(
            selectedDate = selectedDate,
            memoCountByDate = memoCountByDate,
            popupOffset = popupOffset,
            dateFormatter = dateFormatter,
            density = density,
            onDismiss = onDismissPopup,
        )
    }
}

@Composable
private fun HeatmapYearCanvas(
    layout: HeatmapLayout,
    colors: HeatmapColors,
    textPaint: Paint,
    density: androidx.compose.ui.unit.Density,
    selectedDate: LocalDate?,
    thresholds: CalendarHeatmapThresholds,
    onSelect: (HeatmapCellHit) -> Unit,
    onClearSelection: () -> Unit,
    onLongPress: (LocalDate) -> Unit,
) {
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestOnClearSelection by rememberUpdatedState(onClearSelection)
    val latestOnLongPress by rememberUpdatedState(onLongPress)
    val gestureModifier =
        Modifier.pointerInput(layout) {
            detectTapGestures(
                onTap = { offset ->
                    val hit = resolveTappedCell(offset, layout)
                    if (hit == null) latestOnClearSelection() else latestOnSelect(hit)
                },
                onLongPress = { offset ->
                    resolveTappedCell(offset, layout)?.let { hit -> latestOnLongPress(hit.date) }
                },
            )
        }

    val minSpacingPx = with(density) { StatsChartTokens.MonthLabelMinimumSpacing.toPx() }
    val monthLabelPlacements =
        remember(layout.monthLabels, layout.weekWidth, layout.totalWidth, minSpacingPx, textPaint.textSize) {
            resolveMonthLabelPlacements(
                labels = layout.monthLabels,
                weekWidth = layout.weekWidth,
                totalWidth = layout.totalWidth,
                minimumSpacingPx = minSpacingPx,
                textWidth = { text -> textPaint.measureText(text) },
            )
        }

    Canvas(
        modifier = Modifier
            .width(with(density) { layout.totalWidth.toDp() })
            .height(with(density) { layout.totalHeight.toDp() })
            .then(gestureModifier),
    ) {
        drawHeatmapMonthLabels(layout, monthLabelPlacements, textPaint)
        drawHeatmapCells(layout, colors, selectedDate, thresholds)
    }
}

@Composable
private fun HeatmapSelectionPopup(
    selectedDate: LocalDate?,
    memoCountByDate: ImmutableMap<LocalDate, Int>,
    popupOffset: Offset,
    dateFormatter: DateTimeFormatter,
    density: androidx.compose.ui.unit.Density,
    onDismiss: () -> Unit,
) {
    val motionScheme = LocalLomoMotion.current.component
    var activePopupData by remember { mutableStateOf<HeatmapPopupData?>(null) }
    var isPopupVisible by remember { mutableStateOf(false) }

    LaunchedEffect(selectedDate, memoCountByDate, popupOffset) {
        if (selectedDate != null) {
            activePopupData = HeatmapPopupData(selectedDate, memoCountByDate[selectedDate] ?: 0, popupOffset)
            isPopupVisible = true
        } else {
            isPopupVisible = false
        }
    }

    val popupData = activePopupData ?: return
    val transition = updateTransition(targetState = isPopupVisible, label = "PopupVisibility")

    LaunchedEffect(transition.currentState, transition.targetState) {
        if (!transition.currentState && !transition.targetState) {
            activePopupData = null
        }
    }
    if (!transition.currentState && !transition.targetState) return

    val countLabel = pluralStringResource(Res.plurals.calendar_heatmap_memo_count, popupData.count, popupData.count)
    val popupPositionProvider =
        remember(popupData.offset, density) {
            HeatmapPopupPositionProvider(popupData.offset, density)
        }

    androidx.compose.ui.window.Popup(
        popupPositionProvider = popupPositionProvider,
        onDismissRequest = onDismiss,
    ) {
        transition.AnimatedVisibility(
            visible = { it },
            enter =
            fadeIn(animationSpec = motionScheme.fastEffectsSpec()) +
                scaleIn(
                    initialScale = 0.8f,
                    animationSpec = motionScheme.fastSpatialSpec(),
                ),
            exit =
            fadeOut(animationSpec = motionScheme.fastEffectsSpec()) +
                scaleOut(
                    targetScale = 0.8f,
                    animationSpec = motionScheme.fastSpatialSpec(),
                ),
        ) {
            HeatmapPopupCard(
                formattedDate = popupData.date.format(dateFormatter),
                countLabel = countLabel,
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHeatmapMonthLabels(
    layout: HeatmapLayout,
    placements: List<ResolvedMonthLabelPlacement>,
    textPaint: Paint,
) {
    val baselineY = layout.monthLabelHeightPx - StatsChartTokens.MonthLabelBaselineInset.toPx()
    for (label in placements) {
        drawContext.canvas.nativeCanvas.drawText(
            label.text,
            label.drawX,
            baselineY,
            textPaint,
        )
    }
}

internal data class ResolvedMonthLabelPlacement(val text: String, val drawX: Float, val widthPx: Float)

internal fun resolveMonthLabelPlacements(
    labels: List<MonthLabel>,
    weekWidth: Float,
    totalWidth: Float,
    minimumSpacingPx: Float,
    textWidth: (String) -> Float,
): List<ResolvedMonthLabelPlacement> {
    var previousRight = Float.NEGATIVE_INFINITY
    val placements = mutableListOf<ResolvedMonthLabelPlacement>()
    labels.forEach { label ->
        val widthPx = textWidth(label.text).coerceAtLeast(0f)
        val anchoredX = label.week * weekWidth
        val drawX = maxOf(anchoredX, previousRight + minimumSpacingPx)
        val drawRight = drawX + widthPx
        if (drawRight <= totalWidth) {
            placements +=
                ResolvedMonthLabelPlacement(
                    text = label.text,
                    drawX = drawX,
                    widthPx = widthPx,
                )
            previousRight = drawRight
        }
    }
    return placements
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHeatmapCells(
    layout: HeatmapLayout,
    colors: HeatmapColors,
    selectedDate: LocalDate?,
    thresholds: CalendarHeatmapThresholds,
) {
    val cellSize = Size(layout.cellSizePx, layout.cellSizePx)
    val cornerRadius = CornerRadius(layout.cornerRadiusPx)
    val selectionStroke =
        if (selectedDate != null) {
            androidx.compose.ui.graphics.drawscope.Stroke(
                width = StatsChartTokens.SelectionStrokeWidth.toPx(),
            )
        } else {
            null
        }
    for (cell in layout.heatmapCells) {
        val left = cell.week * layout.weekWidth
        val top = layout.monthLabelHeightPx + cell.day * layout.weekWidth

        drawRoundRect(
            color = resolveHeatmapColor(cell.count, colors, thresholds),
            topLeft = Offset(left, top),
            size = cellSize,
            cornerRadius = cornerRadius,
        )

        if (cell.date == selectedDate && selectionStroke != null) {
            drawRoundRect(
                color = colors.level4,
                topLeft = Offset(left, top),
                size = cellSize,
                cornerRadius = cornerRadius,
                style = selectionStroke,
            )
        }
    }
}

private fun resolveHeatmapColor(count: Int, colors: HeatmapColors, thresholds: CalendarHeatmapThresholds): Color =
    when (resolveHeatmapIntensity(count, thresholds)) {
        HeatmapIntensity.Empty -> colors.empty
        HeatmapIntensity.Level1 -> colors.level1
        HeatmapIntensity.Level2 -> colors.level2
        HeatmapIntensity.Level3 -> colors.level3
        HeatmapIntensity.Level4 -> colors.level4
    }

@Composable
private fun HeatmapPopupCard(formattedDate: String, countLabel: String) {
    Surface(
        shape = StatsChartTokens.PopupShape,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = StatsChartTokens.PopupElevation,
        shadowElevation = StatsChartTokens.PopupElevation,
        modifier = Modifier.padding(StatsChartTokens.PopupMargin),
    ) {
        Column(
            modifier =
            Modifier.padding(
                horizontal = StatsChartTokens.PopupHorizontalPadding,
                vertical = StatsChartTokens.PopupVerticalPadding,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = formattedDate,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(StatsChartTokens.PopupTextSpacing))
            Text(
                text = countLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
