package com.lomo.app.feature.statistics

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.core.content.FileProvider
import com.lomo.app.R
import com.lomo.app.feature.common.PendingUiEvent
import com.lomo.app.util.BitmapPngSource
import com.lomo.domain.usecase.SharePngSource
import java.io.File

@Composable
internal fun StatisticsShareEffects(
    context: Context,
    shareImageEvents: List<PendingUiEvent<String>>,
    shareErrorMessage: String?,
    snackbarHostState: SnackbarHostState,
    onShareEventConsumed: (Long) -> Unit,
    onShareFailed: (Throwable) -> Unit,
    onShareErrorConsumed: () -> Unit,
) {
    LaunchedEffect(shareImageEvents) {
        val event = shareImageEvents.lastOrNull() ?: return@LaunchedEffect
        runCatching {
            shareStatisticsImageFile(context = context, filePath = event.payload)
        }.onFailure(onShareFailed)
        onShareEventConsumed(event.id)
    }
    LaunchedEffect(shareErrorMessage) {
        shareErrorMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            onShareErrorConsumed()
        }
    }
}

internal suspend fun captureStatisticsPngSource(graphicsLayer: GraphicsLayer): SharePngSource =
    BitmapPngSource(graphicsLayer.toImageBitmap().asAndroidBitmap())

private fun shareStatisticsImageFile(context: Context, filePath: String) {
    val imageUri =
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            File(filePath),
        )
    val sendIntent =
        Intent(Intent.ACTION_SEND).apply {
            type = "image/png"
            putExtra(Intent.EXTRA_STREAM, imageUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(context.contentResolver, "statistics_image", imageUri)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    context.startActivity(
        Intent.createChooser(
            sendIntent,
            context.getString(R.string.stats_share_sheet_title),
        ),
    )
}
