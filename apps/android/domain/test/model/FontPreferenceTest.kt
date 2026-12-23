package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class FontPreferenceTest : DomainFunSpec() {
    init {
        test("SystemDefault round-trip is identity") {
            val original: FontPreference = FontPreference.SystemDefault
            FontPreference.fromStorageValue(original.storageValue) shouldBe original
        }

        test("UserImported round-trip preserves the id") {
            val original = FontPreference.UserImported("abc-123.ttf")
            val recovered = FontPreference.fromStorageValue(original.storageValue)
            recovered.shouldBeInstanceOf<FontPreference.UserImported>()
            recovered.id shouldBe "abc-123.ttf"
            recovered.axisOverrides shouldBe emptyMap()
            original.storageValue shouldBe "custom:abc-123.ttf"
        }

        test("UserImported round-trip preserves sorted variable axis overrides") {
            val original =
                FontPreference.UserImported(
                    id = "LXGW-VF.ttf",
                    axisOverrides = mapOf("wght" to 450f, "wdth" to 92.5f),
                )

            original.storageValue shouldBe "custom:LXGW-VF.ttf?wdth=92.5&wght=450"
            val recovered = FontPreference.fromStorageValue(original.storageValue)
            recovered shouldBe
                FontPreference.UserImported(
                    id = "LXGW-VF.ttf",
                    axisOverrides = mapOf("wdth" to 92.5f, "wght" to 450f),
                )
        }

        test("malformed axis queries or traversal characters in id are rejected") {
            FontPreference.fromStorageValueOrNull("custom:abc.ttf?") shouldBe null
            FontPreference.fromStorageValueOrNull("custom:abc.ttf?bad=400") shouldBe null
            FontPreference.fromStorageValueOrNull("custom:abc.ttf?wght=NaN") shouldBe null
            FontPreference.fromStorageValueOrNull("custom:abc.ttf?wght=Infinity") shouldBe null
            FontPreference.fromStorageValueOrNull("custom:abc.ttf?wght=400&wght=500") shouldBe null
            FontPreference.fromStorageValueOrNull("custom:a?b.ttf") shouldBe null
            FontPreference.fromStorageValueOrNull("custom:abc.ttf#frag") shouldBe null
        }

        test("null or blank storage value collapses to default") {
            FontPreference.fromStorageValue(null) shouldBe FontPreference.SystemDefault
            FontPreference.fromStorageValue("") shouldBe FontPreference.default()
            FontPreference.fromStorageValue("   ") shouldBe FontPreference.default()
        }

        test("ids containing path separators are rejected for safety") {
            FontPreference.fromStorageValue("custom:../escape.ttf") shouldBe FontPreference.default()
            FontPreference.fromStorageValue("custom:dir/sub.ttf") shouldBe FontPreference.default()
            FontPreference.fromStorageValue("custom:\\\\escape.ttf") shouldBe FontPreference.default()
        }

        test("unknown prefix collapses to default") {
            FontPreference.fromStorageValue("unknown:value") shouldBe FontPreference.default()
            FontPreference.fromStorageValue("custom:") shouldBe FontPreference.default()
        }
    }
}
