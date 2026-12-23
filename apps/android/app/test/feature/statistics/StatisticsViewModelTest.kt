package com.lomo.app.feature.statistics

import com.lomo.app.testing.AppFunSpec
import com.lomo.app.testing.MainDispatcherExtension
import com.lomo.app.testing.fakes.FakeEngineDiagnosticsRecorder
import com.lomo.app.testing.fakes.FakeEngineReadinessRepository
import com.lomo.app.testing.fakes.FakeMemoStatisticsRepository
import com.lomo.app.testing.fakes.FakeMemoStore
import com.lomo.app.testing.screen
import com.lomo.app.testing.testAppConfig
import com.lomo.domain.model.MemoStatistics
import com.lomo.domain.repository.MemoStatisticsRepository
import com.lomo.domain.usecase.MemoStatisticsUseCase
import com.lomo.domain.usecase.PersistShareImageUseCase
import com.lomo.domain.usecase.SharePngSource
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class StatisticsViewModelTest : AppFunSpec() {
    private val summary = MemoStatistics.empty(LocalDate.of(2026, 5, 8))
        .copy(totalMemos = 2, earliestDailyMemoTime = LocalTime.of(8, 15))
    private val reports = MutableStateFlow(summary)
    private var offline = false
    private var failure: Exception? = null
    private lateinit var cache: File
    private val repository = object : MemoStatisticsRepository by FakeMemoStatisticsRepository(FakeMemoStore()) {
        override fun observeMemoStatistics(zone: ZoneId, today: LocalDate) = flow {
            if (offline) throw IOException("unavailable")
            emitAll(reports)
        }
    }
    private val images = PersistShareImageUseCase { prefix, write ->
        failure?.let { throw it }
        val file = File(cache, "$prefix.png")
        file.outputStream().use { write(it) }
        file.absolutePath
    }

    init {
        extension(MainDispatcherExtension(StandardTestDispatcher()))
        beforeTest { cache = kotlin.io.path.createTempDirectory("stats-share").toFile() }
        afterTest { cache.deleteRecursively() }

        test("the share event points to the saved screenshot and disappears when consumed") {
            runTest {
                val page = statisticsPage()
                val image = Screenshot()
                page.shareStatisticsImage(image)
                advanceUntilIdle()

                val event = page.shareImageEvents.value.single()
                val file = File(event.payload)
                file.name shouldBe "stats_share.png"
                file.readBytes().toList() shouldBe listOf<Byte>(1, 2, 3)
                image.closed shouldBe true
                page.shareErrorMessage.value shouldBe null
                page.consumeShareImageEvent(event.id)
                page.shareImageEvents.value shouldBe emptyList()
            }
        }

        for ((cause, message) in listOf(
            IOException("/private/cache/card.png") to "io_failed",
            IllegalStateException("disk full") to "disk full",
        )) {
            test("a failed save reports $message without offering a broken share") {
                runTest {
                    failure = cause
                    val page = statisticsPage()
                    val image = Screenshot()
                    page.shareStatisticsImage(image)
                    advanceUntilIdle()
                    image.closed shouldBe true
                    page.shareErrorMessage.value shouldBe "Failed to share statistics: $message"
                    page.shareImageEvents.value shouldBe emptyList()
                    page.clearShareError()
                    page.shareErrorMessage.value shouldBe null
                }
            }
        }

        test("the first published statistics and subsequent changes appear without a manual refresh") {
            runTest {
                val page = statisticsPage()
                advanceUntilIdle()
                page.uiState.value.shouldBeInstanceOf<StatisticsScreenState.Ready>().statistics shouldBe summary
                reports.value = summary.copy(totalMemos = 9)
                advanceUntilIdle()
                page.uiState.value.shouldBeInstanceOf<StatisticsScreenState.Ready>().statistics.totalMemos shouldBe 9
            }
        }

        test("retry restores the report after the workspace becomes available") {
            runTest {
                offline = true
                val page = statisticsPage()
                advanceUntilIdle()
                page.uiState.value shouldBe StatisticsScreenState.Error
                offline = false
                page.retry()
                advanceUntilIdle()
                page.uiState.value.shouldBeInstanceOf<StatisticsScreenState.Ready>().statistics shouldBe summary
            }
        }
    }

    private fun TestScope.statisticsPage() = screen {
        StatisticsViewModel(
            FakeEngineDiagnosticsRecorder(),
            MemoStatisticsUseCase(repository),
            images,
            testAppConfig(FakeEngineReadinessRepository()),
        )
    }

    private class Screenshot : SharePngSource {
        var closed = false
            private set

        override suspend fun writeTo(output: OutputStream) = output.write(byteArrayOf(1, 2, 3))

        override fun close() {
            closed = true
        }
    }
}
