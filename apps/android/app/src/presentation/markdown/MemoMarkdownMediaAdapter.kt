package com.lomo.app.presentation.markdown

import androidx.compose.runtime.Composable
import com.lomo.domain.model.MediaClass
import com.lomo.ui.component.markdown.MarkdownMediaPresentation
import com.lomo.ui.component.markdown.MarkdownMediaPresentationAdapter
import com.lomo.ui.component.markdown.MarkdownMediaPresentationResolver
import com.lomo.ui.component.media.AudioPlayerCard

private const val MEMO_MARKDOWN_AUDIO_KIND = "audio"
private const val MEMO_MARKDOWN_VIDEO_KIND = "video"

val MemoMarkdownMediaPresentationResolver: MarkdownMediaPresentationResolver = { image ->
    val kind = when (image.mediaClass) {
        MediaClass.AUDIO -> MEMO_MARKDOWN_AUDIO_KIND
        MediaClass.VIDEO -> MEMO_MARKDOWN_VIDEO_KIND
        MediaClass.IMAGE, MediaClass.FILE -> null
    }
    kind?.let { MarkdownMediaPresentation(image.destination, image.description, it) }
}

val MemoMarkdownMediaAdapter =
    MarkdownMediaPresentationAdapter(
        resolver = MemoMarkdownMediaPresentationResolver,
        content = { presentation -> MemoMarkdownMediaContent(presentation) },
    )

@Composable
fun MemoMarkdownMediaContent(presentation: MarkdownMediaPresentation) {
    when (presentation.kind) {
        MEMO_MARKDOWN_AUDIO_KIND -> AudioPlayerCard(relativeFilePath = presentation.source)
        MEMO_MARKDOWN_VIDEO_KIND -> MemoVideo(source = presentation.source)
    }
}
