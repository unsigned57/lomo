package com.lomo.ui.component.input

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import com.lomo.ui.benchmark.benchmarkAnchor
import com.lomo.ui.component.common.LomoSearchBarSurface
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.theme.memoPlatformTextHandleColor

private const val PICKER_OVERLAY_SLIDE_DIVISOR = 12

/**
 * Full-height GPU-animated overlay for [InputSheetPicker].
 * Keeping it decoupled from `InputEditorPanelLayout` avoids per-frame subcomposition of the
 * candidate `LazyColumn` and prevents editor header/canvas relayout jitter while opening.
 */
@Composable
internal fun InputSheetPickerOverlay(picker: InputSheetPicker?, focusRequester: FocusRequester) {
    val visibilityState = remember { MutableTransitionState(picker != null) }
    var retainedPicker by remember { mutableStateOf(picker) }
    visibilityState.targetState = picker != null
    LaunchedEffect(picker) {
        if (picker != null) retainedPicker = picker
    }
    LaunchedEffect(visibilityState.isIdle, visibilityState.currentState, picker) {
        if (picker == null && visibilityState.isIdle && !visibilityState.currentState) {
            retainedPicker = null
        }
    }
    val activePicker = picker ?: retainedPicker ?: return
    val layoutMotion = LocalLomoMotion.current.layout
    AnimatedVisibility(
        visibleState = visibilityState,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn(layoutMotion.defaultEffectsSpec()) +
            slideInVertically(animationSpec = layoutMotion.defaultSpatialSpec()) { it / PICKER_OVERLAY_SLIDE_DIVISOR },
        exit = fadeOut(layoutMotion.fastEffectsSpec()) +
            slideOutVertically(animationSpec = layoutMotion.fastSpatialSpec()) { it / PICKER_OVERLAY_SLIDE_DIVISOR },
    ) {
        InputSheetPickerOverlaySurface(
            picker = activePicker,
            focusRequester = focusRequester,
        )
    }
}

@Composable
private fun InputSheetPickerOverlaySurface(picker: InputSheetPicker, focusRequester: FocusRequester) {
    val density = LocalDensity.current
    val windowWidthPx = LocalWindowInfo.current.containerSize.width
    val statusBarTopPx = WindowInsets.statusBars.getTop(density)
    val expandedForm = remember(windowWidthPx, statusBarTopPx, density) {
        with(density) {
            resolveInputSheetGeometry(
                containerWidth = windowWidthPx.toDp(),
                statusBarTop = statusBarTopPx.toDp(),
            ).expanded
        }
    }
    val cornerShape = RoundedCornerShape(
        topStart = expandedForm.cornerRadius,
        topEnd = expandedForm.cornerRadius,
    )
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier = Modifier
                .width(expandedForm.width)
                .fillMaxHeight()
                .padding(top = expandedForm.topGap)
                .clip(cornerShape)
                .background(MaterialTheme.colorScheme.surface)
                .pointerInput(Unit) { detectTapGestures(onTap = { }) }
                .padding(top = expandedForm.contentTopInset)
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                .padding(
                    horizontal = InputSheetTokens.PanelHorizontalPadding,
                    vertical = InputSheetTokens.HeaderTopInsetCompact,
                ),
        ) {
            InputSheetPickerSearchBar(
                picker = picker,
                focusRequester = focusRequester,
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = InputSheetTokens.HeaderCanvasGap),
            ) {
                picker.content()
            }
        }
    }
}

@Composable
private fun InputSheetPickerSearchBar(picker: InputSheetPicker, focusRequester: FocusRequester) {
    val colorScheme = MaterialTheme.colorScheme
    val searchTextStyle = MaterialTheme.typography.bodyLarge
    val displayStyle = remember(searchTextStyle, colorScheme.onSurface) {
        searchTextStyle.copy(color = colorScheme.onSurface)
    }
    val keyboard = LocalSoftwareKeyboardController.current
    LomoSearchBarSurface(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = InputSheetTokens.SearchBarHeight)
                .padding(horizontal = AppSpacing.ExtraSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            picker.leading()
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = AppSpacing.ExtraSmall),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (picker.query.text.isEmpty() && picker.hint.isNotEmpty()) {
                    Text(
                        text = picker.hint,
                        style = searchTextStyle,
                        color = InputSheetTokens.placeholderColor(colorScheme),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    state = picker.query,
                    scrollState = rememberScrollState(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .benchmarkAnchor(picker.benchmarkTag)
                        .focusRequester(focusRequester),
                    textStyle = displayStyle,
                    cursorBrush = SolidColor(memoPlatformTextHandleColor(colorScheme)),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    onKeyboardAction = KeyboardActionHandler { keyboard?.hide() },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                picker.trailing()
            }
        }
    }
}
