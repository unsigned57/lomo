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
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class NoDeprecatedKeptRuleTest :
    FunSpec({
        test("registers NoDeprecatedKept in the rule set") {
            val rules = LomoArchitectureRuleSetProvider().instance().rules
            rules[RuleName("NoDeprecatedKept")].shouldNotBeNull()
        }

        test("flags @Deprecated on a top-level function in production source") {
            val findings =
                rule("NoDeprecatedKept").findingsForMainSource(
                    """
                package com.lomo.sample

                @Deprecated("use newApi")
                fun oldApi(): Int = 1
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "@Deprecated"
        }

        test("flags @Deprecated on a class declaration in production source") {
            val findings =
                rule("NoDeprecatedKept").findingsForMainSource(
                    """
                package com.lomo.sample

                @Deprecated("use NewWidget")
                class OldWidget
                """,
                )

            findings.shouldHaveSize(1)
        }

        test("flags @Deprecated on a property in production source") {
            val findings =
                rule("NoDeprecatedKept").findingsForMainSource(
                    """
                package com.lomo.sample

                @Deprecated("use newValue")
                val oldValue: Int = 1
                """,
                )

            findings.shouldHaveSize(1)
        }

        test("flags fully qualified @kotlin.Deprecated in production source") {
            val findings =
                rule("NoDeprecatedKept").findingsForMainSource(
                    """
                package com.lomo.sample

                @kotlin.Deprecated("legacy")
                fun legacy(): Int = 0
                """,
                )

            findings.shouldHaveSize(1)
        }

        test("does not flag production source without @Deprecated") {
            val findings =
                rule("NoDeprecatedKept").findingsForMainSource(
                    """
                package com.lomo.sample

                fun fresh(): Int = 1
                """,
                )

            findings shouldBe emptyList()
        }

        test("does not flag @Deprecated in test source") {
            val findings =
                rule("NoDeprecatedKept").findingsForTestSource(
                    """
                package com.lomo.sample

                @Deprecated("used by legacy fixture")
                fun legacyFixture(): Int = 0
                """,
                )

            findings shouldBe emptyList()
        }
    })

private fun rule(name: String, config: Config = Config.empty): Rule =
    checkNotNull(LomoArchitectureRuleSetProvider().instance().rules[RuleName(name)]) {
        "Expected rule '$name' to be registered."
    }.invoke(config)

private fun Rule.findingsForMainSource(code: String) = findingsForSource("src/sample/Fixture.kt", code)

private fun Rule.findingsForTestSource(code: String) = findingsForSource("test/sample/Fixture.kt", code)

private fun Rule.findingsForSource(relativePath: String, code: String): List<dev.detekt.api.Finding> {
    val tempDir = Files.createTempDirectory("lomo-detekt-rule-test")
    val file = tempDir.resolve(relativePath)
    file.parent.createDirectories()
    file.writeText(code.trimIndent())
    return lint(compileForTest(file))
}
