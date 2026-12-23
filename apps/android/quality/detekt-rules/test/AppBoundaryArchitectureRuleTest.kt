package com.lomo.detektrules

import dev.detekt.api.Config
import dev.detekt.api.Finding
import dev.detekt.api.RuleName
import dev.detekt.test.lint
import dev.detekt.test.utils.compileForTest
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class AppBoundaryArchitectureRuleTest :
    FunSpec({
        test("reports a data activity in the app manifest") {
            manifestFindings(
                """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <application><activity android:name="com.lomo.data.DataActivity" /></application>
            </manifest>
        """,
            ).single().message shouldContain "com.lomo.data.DataActivity"
        }

        test("data background components can be registered by the packaging owner") {
            manifestFindings(
                """
            <manifest xmlns:host="http://schemas.android.com/apk/res/android">
              <application>
                <receiver host:name="com.lomo.data.reminder.ReminderAlarmReceiver" host:exported="false" />
                <service host:name="com.lomo.data.recording.RecordingForegroundService" host:exported="false" />
              </application>
            </manifest>
        """,
            ).shouldHaveSize(0)
        }

        test("app-owned components stay legal") {
            manifestFindings(
                """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <application><activity android:name="com.lomo.app.MainActivity" /></application>
            </manifest>
        """,
            ).shouldHaveSize(0)
        }

        test("manifest comments do not instantiate data components") {
            manifestFindings(
                """
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
              <!-- <receiver android:name="com.lomo.data.OldReceiver" /> -->
              <application />
            </manifest>
        """,
            ).shouldHaveSize(0)
        }

        test("changing the Android XML namespace prefix cannot hide a component") {
            manifestFindings(
                """
            <manifest xmlns:host="http://schemas.android.com/apk/res/android">
              <application host:name="com.lomo.data.HiddenApplication" />
            </manifest>
        """,
            ).single().message shouldContain "com.lomo.data.HiddenApplication"
        }

        test("invalid XML fails closed") {
            manifestFindings("<manifest><application>").single().message shouldContain "Invalid app AndroidManifest.xml"
        }

        test("a manifest cannot obtain its policy facts from external entities") {
            manifestFindings(
                """
            <!DOCTYPE manifest SYSTEM "file:///not-a-policy-input">
            <manifest><application /></manifest>
        """,
            ).single().message shouldContain "Invalid app AndroidManifest.xml"
        }
    })

private fun manifestFindings(manifest: String): List<Finding> {
    val rule = checkNotNull(LomoArchitectureRuleSetProvider().instance().rules[RuleName("AppManifestBoundary")]) {
        "AppManifestBoundary must be registered"
    }.invoke(Config.empty)
    val root = Files.createTempDirectory("lomo-manifest-rule")
    try {
        val source = root.resolve("app/src/Fixture.kt")
        source.parent.createDirectories()
        source.writeText("package com.lomo.app\nclass Fixture")
        source.parent.resolve("AndroidManifest.xml").writeText(manifest.trimIndent())
        return rule.lint(compileForTest(source))
    } finally {
        check(root.toFile().deleteRecursively()) { "Cannot clean fixture $root" }
    }
}
