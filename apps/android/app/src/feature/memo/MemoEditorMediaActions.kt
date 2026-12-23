package com.lomo.app.feature.memo

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import com.lomo.app.LocalCameraReturn
import com.lomo.app.R
import com.lomo.app.util.CameraMode
import com.lomo.app.util.PendingCapture
import com.lomo.domain.model.DraftId
import java.io.IOException

internal data class MemoEditorMediaActions(
    val onImageClick: () -> Unit,
    val onCameraClick: () -> Unit,
    val onVideoClick: () -> Unit,
)

internal fun MemoEditorSessionState.pickerMediaType(): ActivityResultContracts.PickVisualMedia.VisualMediaType? = when {
    rootPath == null || imageDirectory == null -> null
    else -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
}

@Composable
internal fun rememberMemoEditorMediaActions(
    controller: MemoEditorController,
    session: MemoEditorSessionState,
    onSaveImages: (
        uris: List<Uri>,
        draftId: DraftId,
        onResult: (List<String>) -> Unit,
        onError: (() -> Unit)?,
    ) -> Unit,
): MemoEditorMediaActions {
    /** The draft that must own newly staged media: an open edit session's durable draft wins. */
    fun effectiveDraftId(): DraftId = controller.editingSession?.draftId ?: session.ownerDraftId
    val context = LocalContext.current
    val onCameraReturn = LocalCameraReturn.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val captureFailedMessage = stringResource(R.string.memo_capture_failed)
    val settingsNotSetMessage = stringResource(R.string.settings_not_set)
    var pending by rememberSaveable { mutableStateOf<PendingCapture?>(null) }

    fun captureError(error: Throwable) {
        val report = session.onCameraCaptureError
        if (report != null) {
            report(error)
        } else {
            Toast.makeText(context, captureFailedMessage, Toast.LENGTH_LONG).show()
        }
    }

    fun reportMissingDirectory() {
        showImageDirectoryMissingToast(context, settingsNotSetMessage, session.onImageDirectoryMissing)
    }

    val mediaPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            if (uris.isNotEmpty()) {
                onSaveImages(uris, effectiveDraftId(), controller::appendImagesMarkdown, null)
            }
        }

    fun finishCapture(success: Boolean) {
        onCameraReturn()
        val capture = pending
        pending = null
        val draft = effectiveDraftId()
        if (capture == null || !capture.accept(success, draft)) {
            if (success) captureError(IOException(captureFailedMessage))
            return
        }
        onSaveImages(
            listOf(capture.uri(context)),
            draft,
            { paths ->
                capture.discard()
                if (capture.belongsTo(effectiveDraftId())) controller.appendImagesMarkdown(paths)
            },
            capture::discard,
        )
    }

    val photo = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture(), ::finishCapture)
    val video = rememberLauncherForActivityResult(ActivityResultContracts.CaptureVideo(), ::finishCapture)

    fun launchCamera(mode: CameraMode) {
        if (session.pickerMediaType() == null) {
            reportMissingDirectory()
            return
        }
        if (pending != null) return
        focus.clearFocus(force = true)
        keyboard?.hide()
        try {
            val capture = PendingCapture.create(context.cacheDir, mode, effectiveDraftId())
            pending = capture
            val launcher = if (mode == CameraMode.VIDEO) video else photo
            launcher.launch(capture.uri(context))
        } catch (error: Exception) {
            pending?.discard()
            pending = null
            captureError(error)
        }
    }

    return MemoEditorMediaActions(
        onImageClick = {
            val type = session.pickerMediaType()
            if (type == null) {
                reportMissingDirectory()
            } else {
                mediaPicker.launch(PickVisualMediaRequest(type))
            }
        },
        onCameraClick = { launchCamera(CameraMode.PHOTO) },
        onVideoClick = { launchCamera(CameraMode.VIDEO) },
    )
}

private fun showImageDirectoryMissingToast(
    context: android.content.Context,
    message: String,
    onImageDirectoryMissing: (() -> Unit)?,
) {
    if (onImageDirectoryMissing != null) {
        onImageDirectoryMissing()
        return
    }

    Toast
        .makeText(
            context,
            message,
            Toast.LENGTH_SHORT,
        ).show()
}
