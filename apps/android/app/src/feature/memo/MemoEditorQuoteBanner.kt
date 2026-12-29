package com.lomo.app.feature.memo

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lomo.app.R
import com.lomo.domain.repository.MemoReferenceRepository
import com.lomo.domain.repository.MemoReferenceRequest
import com.lomo.ui.component.common.LomoIconButton
import com.lomo.ui.component.input.InputEditorDisplayMode
import com.lomo.ui.component.markdown.MemoQuote
import com.lomo.ui.icon.LomoIcon
import com.lomo.ui.icon.LomoIcons
import com.lomo.ui.theme.AppSpacing
import com.lomo.ui.theme.LocalLomoMotion
import com.lomo.ui.util.LocalAppHapticFeedback
import kotlinx.coroutines.CancellationException

data class PendingMemoQuote(
    val targetId: String,
    val timestamp: String,
    val excerpt: String,
    val selection: String? = null,
) {
    init {
        require(targetId.isNotBlank()) { "PendingMemoQuote targetId must not be blank" }
    }
}

internal sealed interface QuoteSubmitResolution {
    data class Ready(val content: String) : QuoteSubmitResolution
    data object FormatFailed : QuoteSubmitResolution
}

internal fun MemoEditorController.attachQuote(quote: PendingMemoQuote, createDraftText: String = "") {
    if (!isVisible) {
        openForCreate(createDraftText)
        pendingQuote = quote
        return
    }
    if (displayMode == InputEditorDisplayMode.Preview) {
        updateDisplayMode(InputEditorDisplayMode.Edit)
    }
    pendingQuote = quote
}

internal fun MemoEditorController.clearPendingQuote() {
    pendingQuote = null
}

internal fun composeQuotedMemoContent(quoteMarkdown: String, body: String): String {
    val trimmedQuote = quoteMarkdown.trimEnd()
    val trimmedBody = body.trim()
    return if (trimmedBody.isEmpty()) trimmedQuote else "$trimmedQuote\n\n$trimmedBody"
}

internal suspend fun resolveSubmittedContentWithPendingQuote(
    pendingQuote: PendingMemoQuote?,
    body: String,
    editorId: String?,
    memoReferenceRepository: MemoReferenceRepository,
): QuoteSubmitResolution {
    if (pendingQuote == null) return QuoteSubmitResolution.Ready(body)
    return try {
        val quoteMarkdown =
            memoReferenceRepository.formatReference(
                MemoReferenceRequest(
                    targetId = pendingQuote.targetId,
                    editorId = editorId,
                    quote = true,
                    selection = pendingQuote.selection,
                ),
            )
        QuoteSubmitResolution.Ready(composeQuotedMemoContent(quoteMarkdown, body))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        QuoteSubmitResolution.FormatFailed
    }
}

@Composable
internal fun PendingMemoQuoteBanner(quote: PendingMemoQuote?, onClear: () -> Unit) {
    val layoutMotion = LocalLomoMotion.current.layout
    val haptic = LocalAppHapticFeedback.current
    val colorScheme = MaterialTheme.colorScheme
    // The editor can enter composition with a quote already attached. Animate that first frame too.
    val visible = remember { MutableTransitionState(false) }
    visible.targetState = quote != null
    AnimatedVisibility(
        visibleState = visible,
        enter =
        expandVertically(animationSpec = layoutMotion.defaultSpatialSpec()) +
            fadeIn(animationSpec = layoutMotion.defaultEffectsSpec()),
        exit =
        shrinkVertically(animationSpec = layoutMotion.defaultSpatialSpec()) +
            fadeOut(animationSpec = layoutMotion.fastEffectsSpec()),
    ) {
        // Keep the outgoing text until the collapse animation has finished.
        val lastQuote = remember { mutableStateOf(quote) }
        if (quote != null) SideEffect { lastQuote.value = quote }
        val current = quote ?: lastQuote.value ?: return@AnimatedVisibility
        MemoQuote(
            label = stringResource(R.string.reference_quoting_label, current.timestamp),
            modifier = Modifier.padding(horizontal = AppSpacing.ExtraSmall, vertical = AppSpacing.ExtraSmall),
            trailing = {
                LomoIconButton(onClick = {
                    haptic.light()
                    onClear()
                }) {
                    LomoIcon(
                        icon = LomoIcons.Close,
                        contentDescription = stringResource(R.string.reference_remove_quote),
                        tint = colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        ) {
            if (current.excerpt.isNotBlank()) {
                Text(
                    text = current.excerpt,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
