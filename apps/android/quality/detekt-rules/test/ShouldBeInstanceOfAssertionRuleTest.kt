package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.api.RuleName
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class ShouldBeInstanceOfAssertionRuleTest :
    FunSpec({
        test("registers the shouldBeInstanceOf assertion guard") {
            val rules = LomoTestStyleRuleSetProvider().instance().rules

            rules[RuleName("ShouldBeInstanceOfAssertion")].shouldNotBeNull()
        }

        test("reports parenthesized type check asserted with shouldBe true") {
            val findings =
                rule("ShouldBeInstanceOfAssertion").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.matchers.shouldBe

                fun assertion(result: Any) {
                    (result is IllegalStateException) shouldBe true
                }
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldBe
                "Use shouldBeInstanceOf<T>() instead of asserting `(x is T) shouldBe true`."
        }

        test("allows ordinary boolean assertions and negative type checks") {
            val findings =
                rule("ShouldBeInstanceOfAssertion").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.matchers.shouldBe

                fun assertion(items: List<String>, result: Any) {
                    items.isEmpty() shouldBe true
                    (result is IllegalArgumentException) shouldBe false
                }
                """,
                )

            findings.shouldHaveSize(0)
        }
    })

private fun rule(name: String, config: Config = Config.empty): Rule =
    checkNotNull(LomoTestStyleRuleSetProvider().instance().rules[RuleName(name)]) {
        "Expected rule '$name' to be registered."
    }.invoke(config)

private fun Rule.findingsForTestSource(code: String): List<dev.detekt.api.Finding> {
    val tempDir = Files.createTempDirectory("lomo-detekt-rule-test")
    val file = tempDir.resolve("test/sample/FixtureTest.kt")
    file.parent.createDirectories()
    file.writeText(code.trimIndent())
    return lint(compileForTest(file))
}
