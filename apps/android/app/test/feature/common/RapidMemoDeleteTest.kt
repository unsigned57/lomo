package com.lomo.app.feature.common

import com.lomo.app.feature.main.MemoUiModel
import com.lomo.app.testing.collectionMemo
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class RapidMemoDeleteTest :
    FunSpec({
        test("given rapid taps before mapping finishes then duplicate deletion cannot reject a different row") {
            runTest {
                val mapping = CompletableDeferred<Unit>()
                val deleted = mutableSetOf<String>()
                val actions = MemoCollectionActions(FakeEngineDiagnosticsRecorder(), backgroundScope) {
                    mapping.await()
                    mockk<MemoUiModel>()
                }
                fun delete(id: String) {
                    actions.removeRow(collectionMemo(id), null, "Failed to delete memo") { memo, _ ->
                        check(deleted.add(memo.id)) { "memo not found" }
                    }
                }
                delete("first")
                delete("first")
                delete("second")
                runCurrent()
                mapping.complete(Unit)
                runCurrent()
                deleted shouldBe setOf("first", "second")
                actions.errorMessage.value shouldBe null
                actions.exitAnimationRegistry.entries.value.values.all { it.mutationCommitted } shouldBe true
            }
        }
    })
