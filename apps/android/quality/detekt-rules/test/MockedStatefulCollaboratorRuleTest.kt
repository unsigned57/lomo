package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.api.RuleName
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class MockedStatefulCollaboratorRuleTest :
    FunSpec({
        test("flags mockk<MemoDao>") {
            val findings = rule().findingsForTestSource(
                """
            package com.lomo.sample

            import io.mockk.mockk

            interface MemoDao
            val dao = mockk<MemoDao>()
            """,
            )
            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Fake"
        }

        test("flags typed property initialised by mockk relaxed") {
            val findings = rule().findingsForTestSource(
                """
            package com.lomo.sample

            import io.mockk.mockk

            interface MemoRepository
            private val repo: MemoRepository = mockk(relaxed = true)
            """,
            )
            findings.shouldHaveSize(1)
        }

        test("allows mockk for non-stateful collaborator type") {
            val findings = rule().findingsForTestSource(
                """
            package com.lomo.sample

            import io.mockk.mockk

            interface Logger
            val logger = mockk<Logger>()
            """,
            )
            findings.shouldHaveSize(0)
        }
    })

private fun rule(config: Config = Config.empty): Rule =
    checkNotNull(LomoTestStyleRuleSetProvider().instance().rules[RuleName("MockedStatefulCollaborator")]) {
        "Expected rule 'MockedStatefulCollaborator' to be registered."
    }.invoke(config)

private fun Rule.findingsForTestSource(code: String): List<dev.detekt.api.Finding> {
    val tempDir = Files.createTempDirectory("lomo-detekt-rule-test")
    val file = tempDir.resolve("test/sample/FixtureTest.kt")
    file.parent.createDirectories()
    file.writeText(code.trimIndent())
    return lint(compileForTest(file))
}
