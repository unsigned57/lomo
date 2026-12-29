package com.lomo.ui.component.stats

import android.graphics.Paint
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import com.lomo.domain.model.CalendarHeatmapIntensity
import com.lomo.domain.model.CalendarHeatmapThresholds
import com.lomo.ui.generated.resources.Res
import com.lomo.ui.generated.resources.calendar_heatmap_date_format
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.coroutines.flow.distinctUntilChanged
import org.jetbrains.compose.resources.stringResource
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun CalendarHeatmap(
    memoCountByDate: ImmutableMap<LocalDate, Int>,
    today: LocalDate,
    thresholds: CalendarHeatmapThresholds,
    modifier: Modifier = Modifier,
    yearBackgroundColor: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    onDateLongPress: (LocalDate) -> Unit = {},
) {
    val datePattern = stringResource(Res.string.calendar_heatmap_date_format)
    val dateFormatter = remember(datePattern) { DateTimeFormatter.ofPattern(datePattern, Locale.getDefault()) }
    val density = LocalDensity.current
    val window = remember(today, memoCountByDate) {
        resolveCalendarHeatmapWindow(
            today = today,
            memoCountByDate = memoCountByDate,
        )
    }
    val colors = rememberHeatmapColors()
    val textPaint =
        rememberHeatmapTextPaint(
            density = density,
            textColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb(),
        )
    var selectedDate by remember { mutableStateOf<LocalDate?>(null) }
    var popupOffset by remember { mutableStateOf(Offset.Zero) }
    val latestOnDateLongPress by rememberUpdatedState(onDateLongPress)
    val haptic = com.lomo.ui.util.LocalAppHapticFeedback.current
    val weekWidth = StatsChartTokens.CalendarCellSize + StatsChartTokens.CalendarCellSpacing
    val lastYearWidthPx = with(density) { (weekWidth * window.years.last().weeks).roundToPx() }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = window.years.lastIndex,
        initialFirstVisibleItemScrollOffset = lastYearWidthPx,
    )
    var pinnedToLatest by remember { mutableStateOf(true) }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (!scrolling) {
                    pinnedToLatest = !listState.canScrollForward
                }
            }
    }

    LaunchedEffect(window.years.size, lastYearWidthPx) {
        if (pinnedToLatest && !listState.isScrollInProgress) {
            listState.scrollToItem(window.years.lastIndex, lastYearWidthPx)
        }
    }

    HeatmapInteractiveContent(
        modifier = modifier,
        window = window,
        colors = colors,
        textPaint = textPaint,
        density = density,
        listState = listState,
        selectedDate = selectedDate,
        popupOffset = popupOffset,
        thresholds = thresholds,
        memoCountByDate = memoCountByDate,
        dateFormatter = dateFormatter,
        yearBackgroundColor = yearBackgroundColor,
        onSelect = { hit, offset ->
            if (selectedDate == hit.date) {
                selectedDate = null
            } else {
                selectedDate = hit.date
                popupOffset = offset
            }
        },
        onClearSelection = { selectedDate = null },
        onLongPress = { date ->
            haptic.longPress()
            latestOnDateLongPress(date)
            selectedDate = null
        },
        onDismissPopup = { selectedDate = null },
    )
}

internal data class HeatmapLayout(
    val cellSizePx: Float,
    val spacingPx: Float,
    val monthLabelHeightPx: Float,
    val cornerRadiusPx: Float,
    val weekWidth: Float,
    val totalWeeks: Int,
    val totalWidth: Float,
    val totalHeight: Float,
    val startDay: LocalDate,
    val today: LocalDate,
    val monthLabels: List<MonthLabel>,
    val heatmapCells: List<HeatmapCell>,
)

internal data class HeatmapColors(
    val empty: Color,
    val level1: Color,
    val level2: Color,
    val level3: Color,
    val level4: Color,
)

internal data class HeatmapPopupData(val date: LocalDate, val count: Int, val offset: Offset)

internal data class CalendarHeatmapWindow(val today: LocalDate, val years: List<HeatmapYear>)

internal data class HeatmapYear(val startDay: LocalDate, val weeks: Int) {
    val year: Int get() = startDay.year
}

internal enum class HeatmapIntensity {
    Empty,
    Level1,
    Level2,
    Level3,
    Level4,
}

internal fun resolveCalendarHeatmapWindow(
    today: LocalDate,
    memoCountByDate: Map<LocalDate, Int>,
): CalendarHeatmapWindow {
    val earliestMemoDate = memoCountByDate.keys.asSequence().filter { !it.isAfter(today) }.minOrNull() ?: today
    val totalWeeks =
        calculateWeeksToCoverEarliestDate(today, earliestMemoDate).coerceAtLeast(MIN_WEEKS)
    val daysToSubtract = (totalWeeks - 1) * DAYS_PER_WEEK + today.dayOfWeek.value % DAYS_PER_WEEK
    val startDay = today.minusDays(daysToSubtract.toLong())
    val years = ArrayList<HeatmapYear>()
    var week = 0
    while (week < totalWeeks) {
        val firstWeek = startDay.plusWeeks(week.toLong())
        val nextJanuary = LocalDate.of(firstWeek.year + 1, 1, 1)
        val firstNewYearWeek = nextJanuary.plusDays(
            ((DAYS_PER_WEEK - nextJanuary.dayOfWeek.value) % DAYS_PER_WEEK).toLong(),
        )
        val remainingWeeks = java.time.temporal.ChronoUnit.WEEKS.between(firstWeek, firstNewYearWeek).toInt()
        val yearWeeks = minOf(totalWeeks - week, remainingWeeks)
        years += HeatmapYear(firstWeek, yearWeeks)
        week += yearWeeks
    }
    return CalendarHeatmapWindow(today, years)
}

internal fun resolveHeatmapIntensity(count: Int, thresholds: CalendarHeatmapThresholds): HeatmapIntensity =
    when (thresholds.intensityForCount(count)) {
        CalendarHeatmapIntensity.Empty -> HeatmapIntensity.Empty
        CalendarHeatmapIntensity.Level1 -> HeatmapIntensity.Level1
        CalendarHeatmapIntensity.Level2 -> HeatmapIntensity.Level2
        CalendarHeatmapIntensity.Level3 -> HeatmapIntensity.Level3
        CalendarHeatmapIntensity.Level4 -> HeatmapIntensity.Level4
    }

@Composable
internal fun rememberHeatmapLayout(
    density: androidx.compose.ui.unit.Density,
    year: HeatmapYear,
    today: LocalDate,
    memoCountByDate: Map<LocalDate, Int>,
): HeatmapLayout {
    val cellSizePx = with(density) { StatsChartTokens.CalendarCellSize.toPx() }
    val spacingPx = with(density) { StatsChartTokens.CalendarCellSpacing.toPx() }
    val monthLabelHeightPx = with(density) { StatsChartTokens.CalendarMonthLabelHeight.toPx() }
    val cornerRadiusPx = with(density) { StatsChartTokens.CellCornerRadius.toPx() }
    val weekWidth = cellSizePx + spacingPx
    val totalWidth = year.weeks * weekWidth
    val totalHeight = monthLabelHeightPx + DAYS_PER_WEEK * weekWidth

    return remember(
        cellSizePx,
        spacingPx,
        monthLabelHeightPx,
        cornerRadiusPx,
        weekWidth,
        year.weeks,
        totalWidth,
        totalHeight,
        year,
        today,
        memoCountByDate,
    ) {
        HeatmapLayout(
            cellSizePx = cellSizePx,
            spacingPx = spacingPx,
            monthLabelHeightPx = monthLabelHeightPx,
            cornerRadiusPx = cornerRadiusPx,
            weekWidth = weekWidth,
            totalWeeks = year.weeks,
            totalWidth = totalWidth,
            totalHeight = totalHeight,
            startDay = year.startDay,
            today = today,
            monthLabels = buildMonthLabels(year.startDay, year.weeks, trimTrailing = year.year == today.year),
            heatmapCells = buildHeatmapCells(year.startDay, today, year.weeks, memoCountByDate),
        )
    }
}

@Composable
private fun rememberHeatmapColors(): HeatmapColors {
    val colorScheme = MaterialTheme.colorScheme
    return remember(colorScheme.surfaceContainerHighest, colorScheme.primary) {
        StatsChartTokens.heatmapColors(colorScheme)
    }
}

@Composable
private fun rememberHeatmapTextPaint(density: androidx.compose.ui.unit.Density, textColor: Int): Paint {
    val densityScale = density.density
    val fontScale = density.fontScale
    return remember(textColor, densityScale, fontScale) {
        val labelFontSizePx = with(density) { StatsChartTokens.LabelFontSize.toPx() }
        Paint().apply {
            color = textColor
            textSize = labelFontSizePx
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.LEFT
        }
    }
}

internal fun heatmapPopupOffset(
    layout: HeatmapLayout,
    hit: HeatmapCellHit,
    horizontalScrollOffsetPx: Float = 0f,
): Offset = Offset(
    hit.col * layout.weekWidth + layout.cellSizePx / 2 - horizontalScrollOffsetPx,
    layout.monthLabelHeightPx + hit.row * layout.weekWidth,
)

internal fun resolveTappedCell(offset: Offset, layout: HeatmapLayout): HeatmapCellHit? {
    val y = offset.y - layout.monthLabelHeightPx
    val hasValidRowOffset = y in 0f..(DAYS_PER_WEEK * layout.weekWidth)
    val col = (offset.x / layout.weekWidth).toInt()
    val row = (y / layout.weekWidth).toInt()
    val isWithinHeatmapBounds = col in 0 until layout.totalWeeks && row in 0..LAST_WEEKDAY_INDEX

    if (!hasValidRowOffset || !isWithinHeatmapBounds) {
        return null
    }

    val date = layout.startDay.plusWeeks(col.toLong()).plusDays(row.toLong())
    return if (date.isAfter(layout.today)) null else HeatmapCellHit(col = col, row = row, date = date)
}

internal data class HeatmapCellHit(val col: Int, val row: Int, val date: LocalDate)

internal data class MonthLabel(val week: Int, val text: String, val year: Int)

internal data class HeatmapCell(val week: Int, val day: Int, val date: LocalDate, val count: Int)

internal class HeatmapPopupPositionProvider(
    private val contentOffset: Offset,
    private val density: androidx.compose.ui.unit.Density,
) : androidx.compose.ui.window.PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: androidx.compose.ui.unit.IntRect,
        windowSize: androidx.compose.ui.unit.IntSize,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection,
        popupContentSize: androidx.compose.ui.unit.IntSize,
    ): androidx.compose.ui.unit.IntOffset {
        val targetX = anchorBounds.left + contentOffset.x
        val targetY = anchorBounds.top + contentOffset.y

        // Center the popup horizontally relative to the target point
        val centeredPopupX = targetX.roundToInt() - (popupContentSize.width / 2)
        val minPopupX = anchorBounds.left
        val maxPopupX = (anchorBounds.right - popupContentSize.width).coerceAtLeast(minPopupX)
        val popupX = centeredPopupX.coerceIn(minPopupX, maxPopupX)

        // Place popup above the target point
        val margin = with(density) { StatsChartTokens.PopupAnchorMargin.roundToPx() }
        val popupY = targetY.toInt() - popupContentSize.height - margin

        return androidx.compose.ui.unit
            .IntOffset(popupX, popupY)
    }
}

internal const val MIN_WEEKS = 52
internal const val DAYS_PER_WEEK = 7
internal const val LAST_WEEKDAY_INDEX = DAYS_PER_WEEK - 1
