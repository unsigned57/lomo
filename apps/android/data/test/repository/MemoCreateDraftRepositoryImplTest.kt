package com.lomo.data.repository

import androidx.datastore.preferences.core.edit
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.testing.DataFunSpec
import com.lomo.data.testing.testLomoDataStore
import com.lomo.data.testing.testPreferences
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.MemoCreateDraft
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

class MemoCreateDraftRepositoryImplTest : DataFunSpec() {
    init {
        test("given a retired plain text draft when read then it is imported once and removed") {
            runTest {
                val preferences = testPreferences(backgroundScope)
                val store = LomoDataStore(preferences)
                preferences.edit { it[LomoDataStoreKeys.RETIRED_DRAFT_TEXT] = "unsent body" }
                val repository = MemoCreateDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )

                repository.read()?.content shouldBe "unsent body"
                // The imported draft carries a durable lease identity and round-trips stably.
                val first = repository.read()
                first?.content shouldBe "unsent body"
                val second = repository.read()
                second?.content shouldBe "unsent body"
                second?.draftId shouldBe first?.draftId
                preferences.data.first()[LomoDataStoreKeys.RETIRED_DRAFT_TEXT].shouldBeNull()
            }
        }

        test("given a written create draft when read then the modeled record round-trips") {
            runTest {
                val store = testLomoDataStore(backgroundScope)
                val repository = MemoCreateDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )

                repository.write(MemoCreateDraft(DraftId("draft-keep"), "kept body"))

                repository.read() shouldBe MemoCreateDraft(DraftId("draft-keep"), "kept body")
                repository.clear()
                repository.read().shouldBeNull()
            }
        }

        test("given a corrupt create draft when read then it fails closed") {
            runTest {
                val preferences = testPreferences(backgroundScope)
                val store = LomoDataStore(preferences)
                preferences.edit { it[LomoDataStoreKeys.MEMO_CREATE_DRAFT] = "{not json" }
                val repository = MemoCreateDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )

                val failure = runCatching { repository.read() }.exceptionOrNull()

                failure.shouldBeInstanceOf<IllegalStateException>()
            }
        }
    }
}
