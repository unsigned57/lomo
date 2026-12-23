package com.lomo.app.feature.memo

import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.shouldBe
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.TimeZone

class MemoBackfillDatePickerConversionTest : AppFunSpec() {
    private lateinit var originalTimeZone: TimeZone

    init {
        beforeTest {
            originalTimeZone = TimeZone.getDefault()
        }
    }

    init {
        afterTest {
            TimeZone.setDefault(originalTimeZone)
        }
    }

    init {
        test("date picker millis are anchored to utc date instead of device time zone") {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val date = LocalDate.of(2026, 5, 5)

            val millis = date.toMemoBackfillDatePickerMillis()

            (millis) shouldBe (date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            (millis.toMemoBackfillLocalDate()) shouldBe (date)
        }
    }

    init {
        test("date picker selected date does not shift back one day in negative offsets") {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val selectedDateMillis =
                LocalDate
                    .of(2026, 1, 1)
                    .atStartOfDay(ZoneOffset.UTC)
                    .toInstant()
                    .toEpochMilli()

            (selectedDateMillis.toMemoBackfillLocalDate()) shouldBe (LocalDate.of(2026, 1, 1))
        }
    }

    init {
        test("backfill click opens picker for new memo regardless of current text") {
            ((shouldOpenMemoBackfillDialog(isEditingExistingMemo = false))) shouldBe true
            ((shouldOpenMemoBackfillDialog(isEditingExistingMemo = true))) shouldBe false
        }
    }

    init {
        test("backfill date time conversion preserves selected seconds") {
            val zone = ZoneId.of("Asia/Shanghai")
            val timestamp =
                combineMemoBackfillDateTimeMillis(
                    date = LocalDate.of(2026, 5, 5),
                    time = LocalTime.of(7, 8, 9),
                    zone = zone,
                )

            (timestamp) shouldBe (
                ZonedDateTime
                    .of(2026, 5, 5, 7, 8, 9, 0, zone)
                    .toInstant()
                    .toEpochMilli()
                )
        }
    }

    init {
        test("backfill badge formatter includes seconds even when app time format omits them") {
            val zone = ZoneId.of("Asia/Shanghai")
            val timestamp =
                ZonedDateTime
                    .of(2026, 5, 5, 7, 8, 9, 0, zone)
                    .toInstant()
                    .toEpochMilli()

            (
                formatMemoBackfillBadgeText(
                    timestampMillis = timestamp,
                    zone = zone,
                )
                ) shouldBe ("2026-05-05 07:08:09")
        }
    }
}
