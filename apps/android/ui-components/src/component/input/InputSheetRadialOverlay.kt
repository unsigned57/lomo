package com.lomo.ui.component.input

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.union
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import com.lomo.ui.component.menu.ActionItemPlacement
import com.lomo.ui.component.menu.ActionItemUi
import com.lomo.ui.component.menu.RadialOverlayVisibilityState
import com.lomo.ui.component.menu.RadialSubActionOverlay
import com.lomo.ui.util.AppHapticFeedback
import kotlinx.collections.immutable.toImmutableList

internal data class InputToolbarRadialRequest(
    val tool: InputToolbarTool,
    val originInScreen: Offset?,
    val onDispatchTool: (InputToolbarTool) -> Unit,
)

/** Preserve the editor's IME focus while the menu samples the window behind it. */
@Stable
internal class InputSheetRadialOverlayController {
    val visibility = RadialOverlayVisibilityState<InputToolbarActionId>()

    var activeRequest by mutableStateOf<InputToolbarRadialRequest?>(null)
        private set

    val isActive: Boolean
        get() = activeRequest != null && visibility.canInteract

    fun open(request: InputToolbarRadialRequest) {
        activeRequest = request
        visibility.open(request.tool.id)
    }

    fun requestDismiss(haptic: AppHapticFeedback) {
        if (visibility.requestDismiss() != null) {
            haptic.medium()
        }
    }

    fun settleDismiss() {
        visibility.settleActiveDismiss()
        if (visibility.activeGroup == null) {
            activeRequest = null
        }
    }

    fun closeImmediately() {
        visibility.completeImmediately()
        activeRequest = null
    }
}

@Composable
internal fun rememberInputSheetRadialOverlayController(shouldClose: Boolean): InputSheetRadialOverlayController {
    val controller = remember { InputSheetRadialOverlayController() }
    LaunchedEffect(shouldClose) {
        if (shouldClose) controller.closeImmediately()
    }
    return controller
}

@Composable
internal fun InputSheetRadialOverlayHost(controller: InputSheetRadialOverlayController, haptic: AppHapticFeedback) {
    val request = controller.activeRequest ?: return
    val subActions = request.tool.subTools.map { subTool ->
        ActionItemUi(
            icon = subTool.icon,
            label = stringResource(subTool.contentDescriptionRes),
            onClick = { request.onDispatchTool(subTool) },
            placement = ActionItemPlacement.Capsule,
        )
    }.toImmutableList()
    val density = LocalDensity.current
    val minBottomInsetPx = WindowInsets.ime.union(WindowInsets.navigationBars).getBottom(density).toFloat()
    RadialSubActionOverlay(
        subActions = subActions,
        focusable = false,
        visible = controller.visibility.targetVisible,
        canInteract = controller.visibility.canInteract,
        originInScreen = request.originInScreen,
        minBottomInsetPx = minBottomInsetPx,
        onSelectSubAction = { subAction ->
            controller.closeImmediately()
            haptic.medium()
            subAction.onClick()
        },
        onDismiss = { controller.requestDismiss(haptic) },
        onDismissSettled = controller::settleDismiss,
    )
}
