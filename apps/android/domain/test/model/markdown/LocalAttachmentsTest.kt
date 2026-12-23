package com.lomo.domain.model.markdown

import com.lomo.domain.model.MediaClass
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe

class LocalAttachmentsTest : DomainFunSpec() {
    init {
        test("sharing keeps each local reference once in reading order with its original type") {
            val photo = MarkdownAttachment("./same.png", MediaClass.IMAGE)
            val voice = MarkdownAttachment("voice/take", MediaClass.AUDIO)
            val video = MarkdownAttachment("images/clip", MediaClass.VIDEO)
            val document = MarkdownAttachment("notes/report.pdf", MediaClass.FILE)
            val rendered = MarkdownRenderDocument(
                sourceByteLength = 256uL,
                blocks = emptyList(),
                plainText = "",
                tagNames = emptyList(),
                attachments = listOf(
                    photo,
                    MarkdownAttachment("HTTP://host/other.png", MediaClass.IMAGE),
                    voice,
                    photo,
                    MarkdownAttachment("https://host/clip", MediaClass.VIDEO),
                    video,
                    MarkdownAttachment(" ", MediaClass.FILE),
                    document,
                ),
            )
            rendered.localAttachments() shouldBe listOf(photo, voice, video, document)
        }
    }
}
