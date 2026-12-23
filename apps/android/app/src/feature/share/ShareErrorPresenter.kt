package com.lomo.app.feature.share

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.lomo.app.R
import com.lomo.domain.model.LanShareStartupFailure
import com.lomo.domain.model.ShareTransferError
import com.lomo.domain.model.ShareTransferErrorCode
import java.util.Locale

object ShareErrorPresenter {
    @Composable
    fun message(feedback: ShareFeedback): String = feedback.detail ?: stringResource(
        when (feedback.problem) {
            ShareProblem.ContentUnavailable -> R.string.share_content_unavailable
            ShareProblem.Disabled -> R.string.share_disabled_in_settings
            ShareProblem.Send -> R.string.share_error_transfer_failed
            ShareProblem.Rename -> R.string.share_device_name_failed
            ShareProblem.Reset -> R.string.share_reset_failed
        },
    )

    @Composable
    fun message(failure: LanShareStartupFailure): String = when (failure) {
        LanShareStartupFailure.DiscoveryStartFailed -> stringResource(R.string.share_discovery_start_failed)
        LanShareStartupFailure.ServiceRegistrationFailed -> stringResource(R.string.share_registration_failed)
    }

    @Composable
    fun message(error: ShareTransferError): String = when (error.code) {
        ShareTransferErrorCode.PAIRING_REQUIRED -> {
            stringResource(R.string.lan_pairing_required)
        }

        ShareTransferErrorCode.ATTACHMENT_RESOLVE_FAILED -> {
            stringResource(R.string.share_error_attachment_resolve_failed)
        }

        ShareTransferErrorCode.TOO_MANY_ATTACHMENTS,
        ShareTransferErrorCode.ATTACHMENT_TOO_LARGE,
        ShareTransferErrorCode.ATTACHMENTS_TOO_LARGE,
        -> {
            stringResource(R.string.share_error_attachment_too_large)
        }

        ShareTransferErrorCode.UNSUPPORTED_ATTACHMENT_TYPE -> {
            stringResource(R.string.share_error_unsupported_attachment_type)
        }

        ShareTransferErrorCode.CONNECTION_FAILED -> {
            stringResource(
                R.string.share_error_connection_failed,
                detail(error.detail.orEmpty()),
            )
        }

        ShareTransferErrorCode.TRANSFER_REJECTED -> {
            val deviceName = error.deviceName?.trim().orEmpty()
            if (deviceName.isNotBlank()) {
                stringResource(R.string.share_error_transfer_rejected_by, deviceName)
            } else {
                stringResource(R.string.share_error_transfer_rejected)
            }
        }

        ShareTransferErrorCode.PEER_REVOKED -> {
            stringResource(R.string.share_error_peer_revoked)
        }

        ShareTransferErrorCode.AUTHENTICATION_FAILED -> {
            stringResource(R.string.share_error_authentication_failed)
        }

        ShareTransferErrorCode.APPROVAL_EXPIRED -> {
            stringResource(R.string.share_error_approval_expired)
        }

        ShareTransferErrorCode.STORAGE_FAILED -> {
            stringResource(R.string.share_error_storage_failed)
        }

        ShareTransferErrorCode.TRANSFER_CANCELLED -> {
            stringResource(R.string.share_error_transfer_cancelled)
        }

        ShareTransferErrorCode.PROTOCOL_FAILED -> {
            stringResource(R.string.share_error_transfer_failed)
        }
    }

    @Composable
    fun detail(detailRaw: String): String = userDetail(detailRaw) ?: stringResource(R.string.share_error_unknown)

    /** Android exceptions can carry a stack trace in the display string. Never render it in a snackbar. */
    internal fun userDetail(message: String?): String? {
        val text = message?.trim() ?: return null
        val normalized = text.lowercase(Locale.ROOT)
        return text.takeIf { it.length in 1..MAX_LENGTH && technicalMarkers.none(normalized::contains) }
    }

    private const val MAX_LENGTH = 200
    private val technicalMarkers = listOf("\n", "\r", "exception", "java.", "kotlin.", "stacktrace", "\tat")
}
