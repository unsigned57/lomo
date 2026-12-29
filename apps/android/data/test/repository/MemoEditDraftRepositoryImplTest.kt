package com.lomo.data.repository

import androidx.datastore.preferences.core.edit
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.data.local.datastore.LomoDataStoreKeys
import com.lomo.data.testing.testLomoDataStore
import com.lomo.data.testing.testPreferences
import com.lomo.domain.model.DraftId
import com.lomo.domain.model.MemoEditDraft
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class MemoEditDraftRepositoryImplTest :
    FunSpec({

        test("given empty or blank preference value when read then null is returned") {
            runTest {
                val preferences = testPreferences(backgroundScope)
                val store = LomoDataStore(preferences)
                val repository = MemoEditDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )

                repository.read().shouldBeNull()

                preferences.edit { it[LomoDataStoreKeys.MEMO_EDIT_DRAFT] = "   " }
                repository.read().shouldBeNull()
            }
        }

        test("given written edit draft when cleared for another vs matching memo then only matching clears") {
            runTest {
                val store = testLomoDataStore(backgroundScope)
                val repository = MemoEditDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )
                val draft =
                    MemoEditDraft(
                        draftId = DraftId("edit-draft-1"),
                        memoId = "memo-alpha",
                        baselineRevision = 7L,
                        baselineFingerprint = "fp-alpha",
                        content = "updated draft text",
                    )

                repository.write(draft)
                repository.read() shouldBe draft

                repository.clear("memo-other")
                repository.read() shouldBe draft

                repository.clear("memo-alpha")
                repository.read().shouldBeNull()
            }
        }

        test("given legacy edit draft without draftId when read then it migrates once canonically") {
            runTest {
                val preferences = testPreferences(backgroundScope)
                val store = LomoDataStore(preferences)
                val legacyPayload =
                    """{"memoId":"memo-legacy","baselineRevision":4,"baselineFingerprint":"fp-4","content":"body"}"""
                preferences.edit { it[LomoDataStoreKeys.MEMO_EDIT_DRAFT] = legacyPayload }
                val repository = MemoEditDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )

                val firstRead = repository.read().shouldNotBeNull()
                val secondRead = repository.read().shouldNotBeNull()
                val persistedJson =
                    Json.parseToJsonElement(
                        preferences.data.first()[LomoDataStoreKeys.MEMO_EDIT_DRAFT].shouldNotBeNull(),
                    ).jsonObject

                firstRead.memoId shouldBe "memo-legacy"
                firstRead.baselineRevision shouldBe 4L
                firstRead.baselineFingerprint shouldBe "fp-4"
                firstRead.content shouldBe "body"
                secondRead shouldBe firstRead
                persistedJson.containsKey("draftId") shouldBe true
            }
        }

        test("given corrupt edit draft json when read then it fails closed") {
            runTest {
                val preferences = testPreferences(backgroundScope)
                val store = LomoDataStore(preferences)
                preferences.edit { it[LomoDataStoreKeys.MEMO_EDIT_DRAFT] = """{"unknownField":true}""" }
                val repository = MemoEditDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )

                shouldThrow<IllegalStateException> {
                    repository.read()
                }
            }
        }

        test("given blank memoId when clear runs then IllegalArgumentException is thrown") {
            runTest {
                val store = testLomoDataStore(backgroundScope)
                val repository = MemoEditDraftRepositoryImpl(
                    store,
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                )

                shouldThrow<IllegalArgumentException> {
                    repository.clear("  ")
                }
            }
        }
    })
