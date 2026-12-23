package com.lomo.app.feature.main

import com.lomo.app.provider.MediaLocations
import com.lomo.app.testing.fakes.FakeMarkdownWorkspaceRepository
import com.lomo.domain.model.Memo
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class MemoMetadataPagingContinuityTest :
    FunSpec({
        test("pin and tag changes appear with the current body while the background renderer is busy") {
            runTest {
                val mapper = MemoUiMapper(
                    dispatcherProvider = DispatcherProvider(StandardTestDispatcher(testScheduler)),
                    markdownWorkspaceRepository = FakeMarkdownWorkspaceRepository(),
                )
                val original = Memo(
                    id = "memo",
                    timestamp = 1L,
                    content = "body",
                    rawContent = "body",
                    dateKey = "2026_11_04",
                    fileFingerprint = "first-fingerprint",
                    contentRevision = 1L,
                )
                mapper.mapToUiModel(original, null, null, MediaLocations())
                val current = original.copy(
                    isPinned = true,
                    isPending = true,
                    updatedAt = 2L,
                    tags = listOf("trip"),
                    fileFingerprint = "second-fingerprint",
                )
                val mapping = async(UnconfinedTestDispatcher(testScheduler)) {
                    mapper.mapToUiModel(current, null, null, MediaLocations())
                }
                mapping.isCompleted shouldBe true
                val after = mapping.await()
                after.memo shouldBe current
                after.renderDocument.plainText shouldBe "body"
                after.tags shouldBe listOf("trip")
            }
        }
    })
