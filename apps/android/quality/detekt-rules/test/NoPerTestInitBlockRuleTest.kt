package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.api.RuleName
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class NoPerTestInitBlockRuleTest :
    FunSpec({
        test("registers NoPerTestInitBlock rule") {
            val rules = LomoTestStyleRuleSetProvider().instance().rules
            rules[RuleName("NoPerTestInitBlock")].shouldNotBeNull()
        }

        test("flags multiple init blocks each holding one test call") {
            val findings =
                rule("NoPerTestInitBlock").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec

                class XTest : FunSpec() {
                    init { test("a") { } }
                    init { test("b") { } }
                    init { test("c") { } }
                }
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "per-test init"
        }

        test("allows single init block with multiple test calls") {
            val findings =
                rule("NoPerTestInitBlock").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec

                class XTest : FunSpec() {
                    init {
                        test("a") { }
                        test("b") { }
                    }
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("allows constructor-block FunSpec form") {
            val findings =
                rule("NoPerTestInitBlock").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec

                class XTest : FunSpec({
                    test("a") { }
                    test("b") { }
                })
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("does not flag non-test class with multiple init blocks") {
            val findings =
                rule("NoPerTestInitBlock").findingsForTestSource(
                    """
                package com.lomo.sample

                class Helper {
                    init { println("one") }
                    init { println("two") }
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
