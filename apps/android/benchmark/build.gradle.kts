// Standalone AndroidX Macrobenchmark module (Java androidTest harness).

import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.HexFormat
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    // Standalone Java harness uses the latest stable AGP independently of the Kotlin
    // toolchain embedded bridge; both resolve through the shared dependency cache.
    id("com.android.library") version "9.5.1"
}

android {
    namespace = "com.lomo.benchmark"
    compileSdk = 37
    compileSdkMinor = 2
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Default planes use Debug on CI emulators. The release plane overrides this with
        // EMULATOR alone and uses profileable semantic anchors. androidx.benchmark records
        // the suppression inside every emitted `*-benchmarkData.json`.
        testInstrumentationRunnerArguments["androidx.benchmark.suppressErrors"] =
            "EMULATOR,DEBUGGABLE"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The self-instrumenting harness uses its debug variant for either target APK.
    buildTypes {
        named("debug") {
            isMinifyEnabled = false
        }
    }
}

// Lomo-owned intermediates live in the cargo-managed artifact namespace, not a second
// repository build tree (quality artifact-layout contract).
layout.buildDirectory.set(file("../../../target/lomo/build/android-benchmark/gradle"))

val uiAutomatorVersion = "2.4.1"

dependencies {
    androidTestImplementation("androidx.benchmark:benchmark-macro-junit4:1.5.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:$uiAutomatorVersion")
    androidTestImplementation("androidx.test.uiautomator:uiautomator-shell:$uiAutomatorVersion")
}

// A connected run can finish successfully even when the Android test engine
// could not reach adb and ran zero tests. One serial + one method must
// produce a fresh JUnit result, including setup methods without benchmark JSON.
val instrumentationTarget = providers.gradleProperty("android.testInstrumentationRunnerArguments.class")
val instrumentationDevice = providers.environmentVariable("ANDROID_SERIAL")
if (instrumentationDevice.isPresent && instrumentationTarget.isPresent) {
    val device = instrumentationDevice.get()
    val target = instrumentationTarget.get()
    val className = target.substringBefore('#')
    val method = target.substringAfter('#', "")
    val results = layout.buildDirectory.dir("outputs/androidTest-results/connected/debug")
    tasks.matching { it.name == "connectedDebugAndroidTest" }.configureEach {
        if (className != "com.lomo.benchmark.LomoMacrobenchmark" || method.isEmpty() ||
            ',' in method
        ) {
                return@configureEach
            }
        val previous = mutableSetOf<String>()
        outputs.upToDateWhen { false }
        doFirst {
            previous.addAll(InstrumentedResult.reports(results.get().asFile).values)
        }
        doLast {
            val changed = InstrumentedResult.reports(results.get().asFile).filterValues { it !in previous }
            check(changed.size == 1) {
                "Expected one fresh result for $method on $device, received ${changed.size}"
            }
            InstrumentedResult.requirePassed(changed.keys.single(), device, className, method)
        }
    }
}

object InstrumentedResult {
    fun reports(directory: File): Map<File, String> {
        if (!directory.exists()) return emptyMap()
        val files = checkNotNull(directory.listFiles()) { "Cannot read test results under $directory" }
        return files.filter { it.name.startsWith("TEST-") && it.extension == "xml" }.associateWith { file ->
            check(Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS))
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
        }
    }

    fun requirePassed(file: File, serial: String, className: String, method: String) {
        val factory = DocumentBuilderFactory.newDefaultInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val doc = factory.newDocumentBuilder().parse(file)
        fun single(name: String): Element {
            val nodes = doc.getElementsByTagName(name)
            check(nodes.length == 1) { "Expected one <$name> in $file" }
            return nodes.item(0) as Element
        }
        fun requireOnePass(counts: Element) {
            val executed = counts.getAttribute("tests")
            check(
                executed == "1" && listOf("failures", "skipped", "errors").all {
                counts.getAttribute(it) == "0"
            }
            ) { "Expected one passing $method on $serial, reported $executed tests in $file" }
        }
        val root = single("testsuites")
        requireOnePass(root)
        val suite = single("testsuite")
        requireOnePass(suite)
        val result = single("testcase")
        val properties = suite.getElementsByTagName("property")
        val device = (0 until properties.length).map { properties.item(it) as Element }
            .single { it.getAttribute("name") == "device" }
        check(
            root == doc.documentElement && suite.parentNode == root && result.parentNode == suite &&
                device.getAttribute("value") == serial && suite.getAttribute("name") == className &&
                result.getAttribute("classname") == className && result.getAttribute("name") == method &&
                listOf("failure", "error", "skipped").all { doc.getElementsByTagName(it).length == 0 },
        ) { "Expected a passing $className#$method on $serial in $file" }
    }
}
