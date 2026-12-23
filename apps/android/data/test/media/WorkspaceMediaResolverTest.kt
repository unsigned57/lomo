package com.lomo.data.media

import com.lomo.data.testing.DataFunSpec
import com.lomo.domain.model.MediaClass
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceAttachmentDirectories
import com.lomo.domain.model.WorkspaceMount
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.io.path.createTempDirectory

class WorkspaceMediaResolverTest : DataFunSpec() {

    private fun resolver(root: File?, voice: File? = null): WorkspaceMediaResolver =
        WorkspaceMediaResolver({ audioMount(root?.absolutePath, voice?.absolutePath) }, mockk())

    init {
        test("sharing follows each selected root and never borrows the same name from the memo folder") {
            val root = createTempDirectory("lomo-share-").toFile()
            try {
                val notes = root.resolve("notes").apply { mkdir() }
                val photos = root.resolve("selected photos").apply { mkdir() }
                val voice = root.resolve("selected recordings").apply { mkdir() }
                notes.resolve("images/item").apply {
                    requireNotNull(parentFile).mkdir()
                    writeText("private")
                }
                photos.resolve("item").writeText("visible")
                voice.resolve("item").writeText("audible")
                val mount = MutableStateFlow(WorkspaceMount.Opening.copy(location = StorageLocation(notes.path)))
                val media = WorkspaceMediaResolver(mount::value, mockk())
                runTest {
                    suspend fun read(path: String, kind: MediaClass) = media.resolve(
                        path,
                        kind,
                    )?.let { File(it).readText() }

                    read("images/item", MediaClass.IMAGE) shouldBe null
                    mount.value = mount.value.copy(
                        attachments = WorkspaceAttachmentDirectories(
                            StorageLocation(photos.path),
                            StorageLocation(voice.path),
                        ),
                    )
                    read("images/item", MediaClass.IMAGE) shouldBe "visible"
                    read("./images/item", MediaClass.FILE) shouldBe "visible"
                    read("voice/item", MediaClass.AUDIO) shouldBe "audible"
                    read("images/../notes/images/item", MediaClass.IMAGE) shouldBe null
                    read(notes.resolve("images/item").absolutePath, MediaClass.IMAGE) shouldBe null
                    read("content://arbitrary/item", MediaClass.IMAGE) shouldBe null
                    mount.value = mount.value.copy(attachments = WorkspaceAttachmentDirectories())
                    read("images/item", MediaClass.IMAGE) shouldBe null
                }
            } finally {
                root.deleteRecursively()
            }
        }

        test("video uses the visual grant independently and yearly playback only reads year media") {
            val root = createTempDirectory("lomo-playback-").toFile()
            try {
                val clip = root.resolve("clip.mp4").apply { writeText("clip") }
                val audio = root.resolve("2026/media/recording.m4a").apply {
                    parentFile?.mkdirs()
                    writeText("audio")
                }
                val location = StorageLocation(root.path)
                val mount = MutableStateFlow(
                    WorkspaceMount.Opening.copy(attachments = WorkspaceAttachmentDirectories(images = location)),
                )
                val player = WorkspaceMediaResolver(mount::value, mockk())
                runTest {
                    player.resolve("images/clip.mp4", MediaClass.VIDEO) shouldBe clip.path
                    player.resolve("2026/media/recording.m4a", MediaClass.AUDIO) shouldBe null
                    mount.value = mount.value.copy(
                        location = location,
                        attachments = WorkspaceAttachmentDirectories(location, location, yearly = true),
                    )
                    player.resolve("2026/media/recording.m4a", MediaClass.AUDIO) shouldBe audio.path
                    player.resolve("clip.mp4", MediaClass.VIDEO) shouldBe null
                }
            } finally {
                root.deleteRecursively()
            }
        }

        test("given a selected voice root when a relative path escapes it then playback cannot read the outside file") {
            val voice = createTempDirectory("lomo-voice-boundary-").toFile()
            val outside = File(voice.parentFile, "escape-${voice.name}.m4a").apply { writeBytes(byteArrayOf(1)) }
            try {
                runTest {
                    resolver(null, voice).resolve("voice/../${outside.name}", MediaClass.AUDIO) shouldBe null
                    resolver(null, voice).resolve("../${outside.name}", MediaClass.AUDIO) shouldBe null
                }
            } finally {
                outside.delete()
                voice.deleteRecursively()
            }
        }
        test(
            "given a selected voice directory when resolving a qualified recording then workspace audio is never substituted",
        ) {
            val root = createTempDirectory("lomo-audio-root-").toFile()
            val selected = createTempDirectory("lomo-audio-selected-").toFile()
            try {
                File(root, "voice").mkdirs()
                File(root, "voice/take.m4a").writeText("wrong workspace audio")
                val recording = File(selected, "take.m4a").apply { writeText("selected audio") }
                runTest {
                    val player = resolver(root, selected)
                    player.resolve("voice/take.m4a", MediaClass.AUDIO) shouldBe recording.absolutePath
                    recording.delete()
                    player.resolve("voice/take.m4a", MediaClass.AUDIO) shouldBe null
                }
            } finally {
                root.deleteRecursively()
                selected.deleteRecursively()
            }
        }
        test(
            "given unset voice directory when bare name exists only in workspace voice then resolver ignores unconfigured voice directory",
        ) {
            val root = createTempDirectory("lomo-voice-switch-").toFile()
            val selected = createTempDirectory("lomo-voice-selected-").toFile()
            try {
                File(root, "voice").mkdirs()
                File(root, "voice/take.m4a").writeBytes(byteArrayOf(1))
                val fresh = File(selected, "take.m4a").apply { writeBytes(byteArrayOf(2)) }
                runTest {
                    val mount = MutableStateFlow(audioMount(root.absolutePath))
                    val resolver = WorkspaceMediaResolver(mount::value, mockk())
                    resolver.resolve("take.m4a", MediaClass.AUDIO) shouldBe null
                    mount.value = audioMount(root.absolutePath, root.absolutePath)
                    resolver.resolve("take.m4a", MediaClass.AUDIO) shouldBe File(root, "voice/take.m4a").absolutePath
                    mount.value = audioMount(root.absolutePath, selected.absolutePath)
                    resolver.resolve("take.m4a", MediaClass.AUDIO) shouldBe fresh.absolutePath
                    fresh.delete()
                    resolver.resolve("take.m4a", MediaClass.AUDIO) shouldBe null
                }
            } finally {
                root.deleteRecursively()
                selected.deleteRecursively()
            }
        }

        test("qualified audio only resolves inside the selected voice directory") {
            val root = createTempDirectory("lomo-audio-qualified-").toFile()
            try {
                File(root, "media/2026").mkdirs()
                File(root, "media/2026/take.m4a").apply { writeBytes(byteArrayOf(1)) }
                val voice = createTempDirectory("lomo-audio-voice-").toFile()
                try {
                    runTest {
                        resolver(root).resolve("media/2026/take.m4a", MediaClass.AUDIO) shouldBe null
                        val selectedFile = File(voice, "media/2026/take.m4a").apply {
                            requireNotNull(parentFile).mkdirs()
                            writeBytes(byteArrayOf(2))
                        }
                        val selectedResolver = resolver(root, voice)
                        selectedResolver.resolve(
                            "media/2026/take.m4a",
                            MediaClass.AUDIO,
                        ) shouldBe selectedFile.absolutePath
                        selectedFile.delete()
                        selectedResolver.resolve("media/2026/take.m4a", MediaClass.AUDIO) shouldBe null
                    }
                } finally {
                    voice.deleteRecursively()
                }
            } finally {
                root.deleteRecursively()
            }
        }

        test("bare basename never searches an unselected directory") {
            val root = createTempDirectory("lomo-audio-nested-").toFile()
            try {
                File(root, "media/2026").mkdirs()
                File(root, "media/2026/take.m4a").apply { writeBytes(byteArrayOf(1)) }

                runTest {
                    resolver(root).resolve("take.m4a", MediaClass.AUDIO) shouldBe null
                }
            } finally {
                root.deleteRecursively()
            }
        }

        test("bare basename resolves through the configured voice base") {
            val root = createTempDirectory("lomo-audio-root-").toFile()
            val voice = createTempDirectory("lomo-audio-voice-").toFile()
            try {
                val file = File(voice, "take.m4a").apply { writeBytes(byteArrayOf(1)) }

                runTest {
                    resolver(root, voice).resolve("take.m4a", MediaClass.AUDIO) shouldBe file.absolutePath
                }
            } finally {
                root.deleteRecursively()
                voice.deleteRecursively()
            }
        }

        test("same basename in two managed media directories fails closed and ignores unconfigured voice") {
            val root = createTempDirectory("lomo-audio-ambiguous-").toFile()
            try {
                File(root, "media/a").mkdirs()
                File(root, "media/b").mkdirs()
                File(root, "media/a/take.m4a").writeBytes(byteArrayOf(1))
                File(root, "media/b/take.m4a").writeBytes(byteArrayOf(2))

                runTest {
                    // Fail closed: two managed claimants, no default winner.
                    resolver(root).resolve("take.m4a", MediaClass.AUDIO) shouldBe null
                }
            } finally {
                root.deleteRecursively()
            }
        }

        test("bare basename with no claimants stays missing") {
            val root = createTempDirectory("lomo-audio-missing-").toFile()
            try {
                runTest {
                    resolver(root).resolve("take.m4a", MediaClass.AUDIO) shouldBe null
                }
            } finally {
                root.deleteRecursively()
            }
        }

        test("lifecycle lane files never claim a bare basename") {
            val root = createTempDirectory("lomo-audio-lane-").toFile()
            try {
                File(root, "media/.lomo-media-stage").mkdirs()
                File(root, "media/.lomo-media-stage/take.m4a").writeBytes(byteArrayOf(1))

                runTest {
                    resolver(root).resolve("take.m4a", MediaClass.AUDIO) shouldBe null
                }
            } finally {
                root.deleteRecursively()
            }
        }
    }
}

internal fun audioMount(root: String?, voice: String? = null): WorkspaceMount = WorkspaceMount.Opening.copy(
    location = root?.let(::StorageLocation),
    attachments = WorkspaceAttachmentDirectories(recordings = voice?.let(::StorageLocation)),
)
