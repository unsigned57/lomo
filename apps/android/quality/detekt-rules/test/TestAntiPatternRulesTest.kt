// architectural-boundary-check
package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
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

class TestAntiPatternRulesTest :
    FunSpec({
        test("registers test anti-pattern guard rules") {
            val rules = LomoTestStyleRuleSetProvider().instance().rules

            rules[RuleName("NoRelaxedMockk")].shouldNotBeNull()
            rules[RuleName("NoThreadSleepInTests")].shouldNotBeNull()
            rules[RuleName("NoInteractionOnlyTest")].shouldNotBeNull()
            rules[RuleName("NoFlowFirstForStateSequence")].shouldNotBeNull()
            rules[RuleName("NoSourceStringBehaviorTest")].shouldNotBeNull()
            rules[RuleName("NoAssertionlessTest")].shouldNotBeNull()
        }

        test("flags relaxed MockK for stateful collaborators") {
            val findings =
                rule("NoRelaxedMockk").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.mockk.mockk

                interface MemoRepository

                class MemoUseCaseTest {
                    private val repository: MemoRepository = mockk(relaxed = true)
                }
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "relaxed"
        }

        test("allows relaxed MockK for Android framework seams") {
            val findings =
                rule("NoRelaxedMockk").findingsForTestSource(
                    """
                package com.lomo.sample

                import android.content.Context
                import io.mockk.mockk

                class AndroidBoundaryTest {
                    private val context: Context = mockk(relaxed = true)
                }
                """,
                )

            findings shouldBe emptyList()
        }

        test("flags Thread.sleep in test source") {
            val findings =
                rule("NoThreadSleepInTests").findingsForTestSource(
                    """
                package com.lomo.sample

                class SlowTest {
                    fun waits() {
                        Thread.sleep(25)
                    }
                }
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "deterministic"
        }

        test("flags interaction-only tests") {
            val findings =
                rule("NoInteractionOnlyTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.mockk.coVerify

                class SaveMemoTest : FunSpec({
                    test("saves memo") {
                        coVerify { repository.saveMemo("body") }
                    }
                })
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "observable"
        }

        test("allows interaction checks with an observable assertion") {
            val findings =
                rule("NoInteractionOnlyTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.kotest.matchers.shouldBe
                import io.mockk.coVerify

                class SaveMemoTest : FunSpec({
                    test("saves memo") {
                        result shouldBe SaveResult.Success
                        coVerify { repository.saveMemo("body") }
                    }
                })
                """,
                )

            findings shouldBe emptyList()
        }

        test("allows interaction checks paired with shouldBeTypeOf") {
            val findings =
                rule("NoInteractionOnlyTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.kotest.matchers.types.shouldBeTypeOf
                import io.mockk.coVerify

                class SaveMemoTest : FunSpec({
                    test("saves memo") {
                        result.shouldBeTypeOf<SaveResult.Success>()
                        coVerify { repository.saveMemo("body") }
                    }
                })
                """,
                )

            findings shouldBe emptyList()
        }

        test("flags ViewModel state flow first usage") {
            val findings =
                rule("NoFlowFirstForStateSequence").findingsForTestSource(
                    relativePath = "test/feature/main/MainViewModelTest.kt",
                    code =
                    """
                    package com.lomo.sample

                    import kotlinx.coroutines.flow.first

                    suspend fun assertState(viewModel: MainViewModel) {
                        viewModel.uiState.first()
                    }
                    """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Turbine"
        }

        test("flags non-architecture source-string behavior tests") {
            val findings =
                rule("NoSourceStringBehaviorTest").findingsForTestSource(
                    relativePath = "test/sample/BusinessLogicTest.kt",
                    code =
                    """
                    package com.lomo.sample

                    import java.io.File
                    import io.kotest.matchers.string.shouldContain

                    class BusinessLogicTest {
                        fun testSource() {
                            val content = File("src/sample/Policy.kt").readText()
                            content shouldContain "class Policy"
                        }
                    }
                    """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Source-string assertion test forbidden"
        }

        test("allows assertions on persisted JSON bytes outside architecture tests") {
            val findings =
                rule("NoSourceStringBehaviorTest").findingsForTestSource(
                    relativePath = "test/sample/SnapshotStoreTest.kt",
                    code =
                    """
                    package com.lomo.sample

                    import java.io.File
                    import io.kotest.matchers.shouldBe

                    class SnapshotStoreTest {
                        fun testSnapshot() {
                            val file = File("snapshot.json")
                            file.readText().contains("workspace-1") shouldBe true
                        }
                    }
                    """,
                )

            findings shouldBe emptyList()
        }

        test("allows source-string test if in architecture package") {
            val findings =
                rule("NoSourceStringBehaviorTest").findingsForTestSource(
                    relativePath = "test/sample/architecture/DomainPurityTest.kt",
                    code =
                    """
                    package com.lomo.sample.architecture

                    import java.io.File
                    import io.kotest.matchers.string.shouldContain

                    class DomainPurityTest {
                        fun testSource() {
                            val content = File("src/sample/Policy.kt").readText()
                            content shouldContain "class Policy"
                        }
                    }
                    """,
                )

            findings shouldBe emptyList()
        }

        test("allows source-string test if architectural-boundary-check marker is present") {
            val findings =
                rule("NoSourceStringBehaviorTest").findingsForTestSource(
                    relativePath = "test/sample/BusinessLogicTest.kt",
                    code =
                    """
                    // architectural-boundary-check
                    package com.lomo.sample

                    import java.io.File
                    import io.kotest.matchers.string.shouldContain

                    class BusinessLogicTest {
                        fun testSource() {
                            val content = File("src/sample/Policy.kt").readText()
                            content shouldContain "class Policy"
                        }
                    }
                    """,
                )

            findings shouldBe emptyList()
        }

        test("flags test with no assertions and no verify") {
            val findings =
                rule("NoAssertionlessTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec

                class SampleTest : FunSpec({
                    test("does work without assertion") {
                        val x = 1 + 1
                    }
                })
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Assertionless test detected"
        }

        test("allows test with Kotest should assertion") {
            val findings =
                rule("NoAssertionlessTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.kotest.matchers.shouldBe

                class SampleTest : FunSpec({
                    test("verifies calculation") {
                        (1 + 1) shouldBe 2
                    }
                })
                """,
                )

            findings shouldBe emptyList()
        }

        test("allows test with assert or fail call") {
            val findings =
                rule("NoAssertionlessTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec

                class SampleTest : FunSpec({
                    test("verifies condition") {
                        assertTrue(true)
                    }
                })
                """,
                )

            findings shouldBe emptyList()
        }

        test("delegates test with verify calls to interaction-only rule without flagging here") {
            val findings =
                rule("NoAssertionlessTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.mockk.verify

                class SampleTest : FunSpec({
                    test("only verifies mock") {
                        verify { mock.call() }
                    }
                })
                """,
                )

            findings shouldBe emptyList()
        }

        test("a callback assertion counts even when its fixture is declared in the same file") {
            val source = """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.kotest.matchers.shouldBe

                class LookupTest : FunSpec({
                    test("the new title is visible") {
                        withLibrary { title -> title shouldBe "New title" }
                    }
                })

                private fun withLibrary(block: (String) -> Unit) { block("New title") }
            """
            rule("NoAssertionlessTest").findingsForTestSource(source) shouldBe emptyList()
        }

        test("assertion words in strings, comments or variable names cannot rescue a test") {
            val source = """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec

                class LookupTest : FunSpec({
                    test("just words") {
                        // shouldBe true
                        val expected = "assertEquals"
                        println(expected)
                    }
                    test("verify is just the title") { println("verify") }
                })
            """
            rule("NoAssertionlessTest").findingsForTestSource(source).shouldHaveSize(2)
        }

        test("mock verification needs an outcome outside the verification block") {
            val source = """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.kotest.matchers.shouldBe
                import io.mockk.verify

                class LookupTest : FunSpec({
                    test("words") { verify { backend.lookup("a shouldBe b") } }
                    test("argument matcher") { verify { backend.lookup(match { it shouldBe "a" }) } }
                    test("observable rows") {
                        verify { backend.lookup("a") }
                        screen.rows shouldBe listOf("a")
                    }
                })
            """
            rule("NoInteractionOnlyTest").findingsForTestSource(source).shouldHaveSize(2)
        }

        test("allows a test that delegates assertions to a same-file scenario helper") {
            val findings =
                rule("NoAssertionlessTest").findingsForTestSource(
                    """
                package com.lomo.sample

                import io.kotest.core.spec.style.FunSpec
                import io.kotest.matchers.shouldBe

                class SampleTest : FunSpec() {
                    init {
                        test("delegates to helper") { `delegates to helper`() }
                    }

                    private fun `delegates to helper`() {
                        (1 + 1) shouldBe 2
                    }
                }
                """,
                )

            findings shouldBe emptyList()
        }
    })

private fun rule(name: String, config: Config = Config.empty): Rule =
    checkNotNull(LomoTestStyleRuleSetProvider().instance().rules[RuleName(name)]) {
        "Expected rule '$name' to be registered."
    }.invoke(config)

private fun Rule.findingsForTestSource(
    code: String,
    relativePath: String = "test/sample/FixtureTest.kt",
): List<Finding> {
    val tempDir = Files.createTempDirectory("lomo-detekt-rule-test")
    val file = tempDir.resolve(relativePath)
    file.parent.createDirectories()
    file.writeText(code.trimIndent())
    return lint(compileForTest(file))
}
