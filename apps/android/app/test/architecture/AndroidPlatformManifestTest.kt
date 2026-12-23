package com.lomo.app.architecture

// architectural-boundary-check: Android consumes these packaging resources independently of Kotlin.
import com.lomo.app.testing.AppFunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AndroidPlatformManifestTest : AppFunSpec() {
    init {
        test("reminders and recording have their permissions and private actions stay private") {
            manifest.children("uses-permission").map { it.android("name") }.shouldContainAll(
                "android.permission.POST_NOTIFICATIONS",
                "android.permission.SCHEDULE_EXACT_ALARM",
                "android.permission.USE_EXACT_ALARM",
                "android.permission.RECEIVE_BOOT_COMPLETED",
                "android.permission.RECORD_AUDIO",
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            )
            val receivers = application.children("receiver").associateBy { it.android("name") }
            receivers.values.flatMap { it.actions() }.none {
                it.android("name") == "android.intent.action.LOCKED_BOOT_COMPLETED"
            } shouldBe true
            listOf("ReminderAlarmReceiver", "ReminderActionReceiver").forEach { name ->
                receivers.getValue("com.lomo.data.reminder.$name").android("exported") shouldBe "false"
            }
            receivers.getValue("com.lomo.data.reminder.ReminderBootReceiver").android("exported") shouldBe "true"
            receivers.getValue("com.lomo.data.recording.RecordingActionReceiver").android("exported") shouldBe "false"
            val recording = application.children("service").single {
                it.android("name") == "com.lomo.data.recording.RecordingForegroundService"
            }
            recording.android("foregroundServiceType") shouldBe "microphone"
            recording.android("exported") shouldBe "false"
        }

        test("selected plain text can be saved from the system toolbar in either language") {
            val save = application.children("activity").filter { it.android("exported") == "true" }
                .flatMap { it.children("intent-filter") }
                .single { filter ->
                    filter.children("action").any { it.android("name") == "android.intent.action.PROCESS_TEXT" }
                }
            save.children("category").map { it.android("name") }.shouldContainAll("android.intent.category.DEFAULT")
            save.children("data").map { it.android("mimeType") }.shouldContainAll("text/plain")
            string(save.android("label"), "values") shouldBe "Save to Lomo"
            string(save.android("label"), "values-zh-rCN") shouldBe "保存到 Lomo"
        }

        test("Android offers English and Chinese and persists the selection on pre-33 devices") {
            xml(application.android("localeConfig")).children("locale").map { it.android("name") }
                .shouldContainAll("en", "zh-CN")
            val holder = application.children("service").single {
                it.android("name") == "androidx.appcompat.app.AppLocalesMetadataHolderService"
            }
            holder.android("enabled") shouldBe "false"
            holder.children("meta-data").single { it.android("name") == "autoStoreLocales" }
                .android("value") shouldBe "true"
        }

        test("cloud backup and device transfer exclude secrets, launch commands, work and settings") {
            application.android("allowBackup") shouldBe "false"
            application.android("fullBackupContent") shouldBe "false"
            val rules = xml(application.android("dataExtractionRules"))
            for (domain in listOf("cloud-backup", "device-transfer")) {
                rules.children(domain).single().children("exclude")
                    .map { it.getAttribute("domain") to it.getAttribute("path").trimEnd('/') }
                    .shouldContainAll(
                        "sharedpref" to "git_credentials.xml",
                        "sharedpref" to "webdav_credentials.xml",
                        "sharedpref" to "s3_credentials.xml",
                        "sharedpref" to "trusted_launch_intents.xml",
                        "sharedpref" to "external_app_commands.xml",
                        "database" to "androidx.work.workdb",
                        "file" to "datastore",
                    )
            }
        }

        test("the launcher discovers four localized home screen widgets in the isolated process") {
            val providers = application.children("receiver").filter { receiver ->
                receiver.actions().any { it.android("name") == "android.appwidget.action.APPWIDGET_UPDATE" }
            }
            providers.map { receiver ->
                receiver.android("process") shouldBe ":widget"
                receiver.android("exported") shouldBe "true"
                val metadata = receiver.children("meta-data").single {
                    it.android("name") == "android.appwidget.provider"
                }
                val widget = xml(metadata.android("resource"))
                widget.tagName shouldBe "appwidget-provider"
                widget.android("widgetCategory").split("|").shouldContain("home_screen")
                val label = receiver.android("label")
                string(label, "values") to string(label, "values-zh-rCN")
            }.shouldContainExactlyInAnyOrder(
                "Quick Notes" to "速记与动态",
                "Tasks" to "待办清单",
                "Heatmap & Streak" to "热力图与统计",
                "Daily Memory" to "每日回顾",
            )
        }
    }

    private val app = generateSequence(File(checkNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .map { it.resolve("apps/android/app") }.first { it.resolve("src/AndroidManifest.xml").isFile }
    private val manifest = readXml("src/AndroidManifest.xml")
    private val application = manifest.children("application").single()

    private fun readXml(path: String): Element = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(app.resolve(path)).documentElement

    private fun xml(reference: String): Element {
        require(reference.startsWith("@xml/"))
        return readXml("res/" + reference.removePrefix("@") + ".xml")
    }

    private fun string(reference: String, folder: String): String = readXml("res/$folder/strings.xml")
        .children("string").single { it.getAttribute("name") == reference.removePrefix("@string/") }.textContent

    private fun Element.android(name: String) = getAttributeNS("http://schemas.android.com/apk/res/android", name)

    private fun Element.actions() = children("intent-filter").flatMap { it.children("action") }

    private fun Element.children(tag: String) = (0 until childNodes.length)
        .mapNotNull { childNodes.item(it) as? Element }.filter { it.tagName == tag }
}
