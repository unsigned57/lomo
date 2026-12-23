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

class NoSwallowedResultRuleTest :
    FunSpec({
        test("registers NoSwallowedResult in the rule set") {
            val rules = LomoArchitectureRuleSetProvider().instance().rules
            rules[RuleName("NoSwallowedResult")].shouldNotBeNull()
        }

        test("flags runCatching followed by getOrNull in production source") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? = runCatching { compute() }.getOrNull()

                private fun compute(): String = "ok"
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Swallowed Result"
        }

        test("flags runCatching followed by getOrDefault with empty list literal") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun loadList(): List<String> =
                    runCatching { compute() }.getOrDefault(emptyList())

                private fun compute(): List<String> = listOf("ok")
                """,
                )

            findings.shouldHaveSize(1)
        }

        test("flags runCatching followed by getOrElse with constant lambda body") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun loadOrNull(): String? =
                    runCatching { compute() }.getOrElse { null }

                private fun compute(): String = "ok"
                """,
                )

            findings.shouldHaveSize(1)
        }

        test("flags runCatching followed by map then getOrNull (map does not observe failure)") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? =
                    runCatching { compute() }.map { it + "!" }.getOrNull()

                private fun compute(): String = "ok"
                """,
                )

            findings.shouldHaveSize(1)
        }

        test("ignores runCatching ending in getOrThrow") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String = runCatching { compute() }.getOrThrow()

                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("ignores runCatching followed by fold") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String = runCatching { compute() }.fold(
                    onSuccess = { it },
                    onFailure = { "fallback" },
                )

                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("ignores runCatching with onFailure before silent terminal") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? =
                    runCatching { compute() }
                        .onFailure { log(it) }
                        .getOrNull()

                private fun log(t: Throwable) { t.printStackTrace() }
                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("ignores runCatching followed by recover before silent terminal") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? =
                    runCatching { compute() }
                        .recover { fallback() }
                        .getOrNull()

                private fun fallback(): String = "fallback"
                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("ignores getOrDefault with non-literal argument (real fallback computation)") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String = runCatching { compute() }.getOrDefault(computeFallback())

                private fun computeFallback(): String = "f"
                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("ignores getOrElse with side-effecting lambda body") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? =
                    runCatching { compute() }.getOrElse { t -> handle(t); null }

                private fun handle(t: Throwable) { t.printStackTrace() }
                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("ignores violation with behavior-contract opt-out comment on preceding line") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? {
                    // behavior-contract: silent-result-ok: caller deliberately accepts null on parse failure
                    return runCatching { compute() }.getOrNull()
                }

                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("ignores violation with same-line trailing behavior-contract opt-out comment") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? =
                    runCatching { compute() }.getOrNull() // behavior-contract: silent-result-ok: format mismatch is normal

                private fun compute(): String = "ok"
                """,
                )

            findings shouldBe emptyList()
        }

        test("still flags violation when preceding comment lacks the silent-result-ok marker") {
            val findings =
                rule("NoSwallowedResult").findingsForMainSource(
                    """
                package com.lomo.sample

                fun load(): String? {
                    // behavior-contract: returns parsed value or null
                    return runCatching { compute() }.getOrNull()
                }

                private fun compute(): String = "ok"
                """,
                )

            findings.shouldHaveSize(1)
        }

        test("does not flag offending pattern in test source") {
            val findings =
                rule("NoSwallowedResult").findingsForTestSource(
                    """
                package com.lomo.sample

                fun load(): String? = runCatching { compute() }.getOrNull()

                private fun compute(): String = "ok"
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
