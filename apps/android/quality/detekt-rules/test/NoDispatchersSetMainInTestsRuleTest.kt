package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Rule
import dev.detekt.api.RuleName
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class NoDispatchersSetMainInTestsRuleTest :
    FunSpec({
        test("flags Dispatchers.setMain in feature test source") {
            val findings = rule().findingsForTestSource(
                "test/sample/FeatureTest.kt",
                """
            package com.lomo.sample

            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.test.StandardTestDispatcher

            fun setup() {
                Dispatchers.setMain(StandardTestDispatcher())
            }
            """,
            )
            findings.shouldHaveSize(1)
        }

        test("allows production source uses") {
            val findings = rule().findingsForTestSource(
                "src/sample/Setup.kt",
                """
            package com.lomo.sample

            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.test.StandardTestDispatcher

            fun setup() {
                Dispatchers.setMain(StandardTestDispatcher())
            }
            """,
            )
            findings.shouldHaveSize(0)
        }

        test("allows MainDispatcherExtension implementation file itself") {
            val findings = rule().findingsForTestSource(
                "test/testing/MainDispatcherExtension.kt",
                """
            package com.lomo.app.testing

            import kotlinx.coroutines.Dispatchers

            class MainDispatcherExtension {
                fun bind() { Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher()) }
            }
            """,
            )
            findings.shouldHaveSize(0)
        }
    })

private fun rule(config: Config = Config.empty): Rule =
    checkNotNull(LomoTestStyleRuleSetProvider().instance().rules[RuleName("NoDispatchersSetMainInTests")]) {
        "Expected rule 'NoDispatchersSetMainInTests' to be registered."
    }.invoke(config)

private fun Rule.findingsForTestSource(relativePath: String, code: String): List<dev.detekt.api.Finding> {
    val tempDir = Files.createTempDirectory("lomo-detekt-rule-test")
    val file = tempDir.resolve(relativePath)
    file.parent.createDirectories()
    file.writeText(code.trimIndent())
    return lint(compileForTest(file))
}
