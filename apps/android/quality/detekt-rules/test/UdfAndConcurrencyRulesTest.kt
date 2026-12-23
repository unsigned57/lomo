package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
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

class UdfAndConcurrencyRulesTest :
    FunSpec({
        test("ViewModelSingleStateFlow: flags ViewModel with no screen-state machine flow") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow

                class SampleViewModel : ViewModel() {
                    private val _query = MutableStateFlow("")
                    private val _isLoading = MutableStateFlow(false)
                }
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Missing screen-state machine"
            findings.single().message shouldContain "quality/udf-contract.md"
            findings.single().message shouldContain "session-facade-ok"
        }

        test("ViewModelSingleStateFlow: allows exactly one combine/stateIn machine with private mutable inputs") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val query: String, val loading: Boolean)

                class SampleViewModel : ViewModel() {
                    private val _query = MutableStateFlow("")
                    private val _isLoading = MutableStateFlow(false)

                    val uiState: StateFlow<SampleState> =
                        combine(_query, _isLoading) { query, loading -> SampleState(query, loading) }
                            .stateIn(viewModelScope, appWhileSubscribed(), SampleState("", false))
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("ViewModelSingleStateFlow: allows machine exposed from private MutableStateFlow backing via asStateFlow") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)

                class SampleViewModel : ViewModel() {
                    private val _state = MutableStateFlow(SampleState("init"))
                    val state: StateFlow<SampleState> = _state.asStateFlow()
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("ViewModelSingleStateFlow: allows machine delegated from a constructor dependency") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)

                class SampleViewModel(
                    private val coordinator: SampleCoordinator,
                ) : ViewModel() {
                    val state: StateFlow<SampleState> = coordinator.state
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("ViewModelSingleStateFlow: flags ViewModel exposing two in-VM built screen-state machines") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)
                data class SampleHistoryState(val entries: List<String>)

                class SampleViewModel : ViewModel() {
                    private val _state = MutableStateFlow(SampleState(""))
                    private val _history = MutableStateFlow(SampleHistoryState(emptyList()))

                    val uiState: StateFlow<SampleState> = _state.asStateFlow()
                    val historyState: StateFlow<SampleHistoryState> = _history.asStateFlow()
                }
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Multiple in-VM built screen-state machine flows in SampleViewModel"
            findings.single().message shouldContain "quality/udf-contract.md"
        }

        test(
            "ViewModelSingleStateFlow: allows one built machine plus delegated re-exposures of dependency-owned state",
        ) {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)
                data class SamplePrefsState(val theme: String)
                data class SampleHistoryState(val entries: List<String>)

                class SampleViewModel(
                    private val coordinator: SampleCoordinator,
                ) : ViewModel() {
                    val uiState: StateFlow<SampleState> =
                        combine(coordinator.state) { state -> state }
                            .stateIn(viewModelScope, appWhileSubscribed(), SampleState(""))

                    val appPreferences: StateFlow<SamplePrefsState> = coordinator.prefs
                    val versionHistoryState: StateFlow<SampleHistoryState> = coordinator.historyState
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("ViewModelSingleStateFlow: class-level session-facade-ok marker skips all checks") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow

                // behavior-contract: session-facade-ok: wraps the recording session, no screen state machine
                class SampleViewModel : ViewModel() {
                    val state = MutableStateFlow("recording")
                    private var sessionId: String = ""
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("ViewModelSingleStateFlow: flags exposed MutableStateFlow, MutableState, and mutableStateOf state") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.compose.runtime.MutableState
                import androidx.compose.runtime.mutableStateOf
                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)

                class SampleViewModel : ViewModel() {
                    val state = MutableStateFlow(SampleState(""))
                    val counter: MutableState<Int> = mutableStateOf(0)
                    val label = mutableStateOf("")

                    val uiState: StateFlow<SampleState> =
                        combine(state) { it }
                            .stateIn(viewModelScope, appWhileSubscribed(), SampleState(""))
                }
                """,
                )

            findings.shouldHaveSize(3)
            findings.forEach { finding -> finding.message shouldContain "Forbidden exposed mutable state" }
            findings.forEach { finding -> finding.message shouldContain "quality/udf-contract.md" }
            findings.forEach { finding -> finding.message shouldContain "session-facade-ok" }
        }

        test("ViewModelSingleStateFlow: allows private MutableStateFlow backing") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)

                class SampleViewModel : ViewModel() {
                    private val _state = MutableStateFlow(SampleState(""))

                    val uiState: StateFlow<SampleState> =
                        combine(_state) { it }
                            .stateIn(viewModelScope, appWhileSubscribed(), SampleState(""))
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("ViewModelSingleStateFlow: flags var business property") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.flow.MutableStateFlow
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)

                class SampleViewModel : ViewModel() {
                    private var currentQuery: String = ""

                    val uiState: StateFlow<SampleState> =
                        combine(flows.initial) { it }
                            .stateIn(viewModelScope, appWhileSubscribed(), SampleState(""))
                }
                """,
                )

            findings.shouldHaveSize(1)
            findings.single().message shouldContain "Forbidden 'var' business property 'currentQuery'"
            findings.single().message shouldContain "quality/udf-contract.md"
        }

        test("ViewModelSingleStateFlow: allows var Job cancellation handles") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "app/src/feature/SampleViewModel.kt",
                    """
                package com.lomo.app.feature

                import androidx.lifecycle.ViewModel
                import kotlinx.coroutines.Job
                import kotlinx.coroutines.flow.MutableStateFlow
                import kotlinx.coroutines.flow.StateFlow

                data class SampleState(val title: String)

                class SampleViewModel : ViewModel() {
                    private var searchJob: Job? = null
                    private var syncJob: Job = Job()

                    val uiState: StateFlow<SampleState> =
                        combine(flows.initial) { it }
                            .stateIn(viewModelScope, appWhileSubscribed(), SampleState(""))
                }
                """,
                )

            findings.shouldHaveSize(0)
        }

        test("ViewModelSingleStateFlow: ignores ViewModel outside /app/src/") {
            val findings =
                rule("ViewModelSingleStateFlow").findingsForSource(
                    "data/src/repository/SampleViewModel.kt",
                    """
                package com.lomo.data.repository

                import kotlinx.coroutines.flow.MutableStateFlow

                class SampleViewModel {
                    private val _query = MutableStateFlow("")
                    private var currentQuery: String = ""
                }
                """,
                )

            findings.shouldHaveSize(0)
        }
    })

private fun rule(name: String): Rule = LomoArchitectureRuleSetProvider()
    .instance()
    .rules[RuleName(name)]
    ?.invoke(Config.empty)
    ?: error("Rule '$name' is not registered in LomoArchitectureRuleSetProvider")

private fun Rule.findingsForSource(relativePath: String, code: String): List<Finding> {
    val tempDir = Files.createTempDirectory("detekt-test")
    val file = tempDir.resolve(relativePath)
    file.parent?.createDirectories()
    file.writeText(code.trimIndent())
    val ktFile = compileForTest(file)
    return lint(ktFile)
}
