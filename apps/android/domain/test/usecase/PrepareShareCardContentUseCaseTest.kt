package com.lomo.domain.usecase

import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe

class PrepareShareCardContentUseCaseTest : DomainFunSpec() {
    private val prepare = PrepareShareCardContentUseCase()

    init {
        test("the card keeps the full body and all tags before any layout-specific limits") {
            val body = "x".repeat(4500)
            val tags = (1..8).map { "feature_with_a_long_name_$it" }
            val card = prepare(rendered(body), tags)
            card.bodyText shouldBe body
            card.tags shouldBe tags
        }

        test("explicit tags take precedence and are deduplicated without changing their first appearance") {
            val card = prepare(
                rendered("read  more #alpha/beta #other", "other"),
                listOf(" #alpha/beta ", "##alpha/beta", "", " #next"),
            )
            card.tags shouldBe listOf("alpha/beta", "next")
            card.bodyText shouldBe "read  more  #other"
        }

        test("empty selections use rendered tags and preserve prose, paragraph breaks and longer words") {
            val body = "line1  line2\n\n\nline3 #topic-long /page#topic #topic"
            val card = prepare(rendered(body, "topic"), listOf(" ", "#"))
            card.tags shouldBe listOf("topic")
            card.bodyText shouldBe "line1  line2\n\n\nline3 #topic-long /page#topic"
        }
    }

    private fun rendered(body: String, vararg tags: String) = MarkdownRenderDocument(
        sourceByteLength = body.encodeToByteArray().size.toULong(),
        plainText = body,
        tagNames = tags.toList(),
        attachments = emptyList(),
        blocks = emptyList(),
    )
}
