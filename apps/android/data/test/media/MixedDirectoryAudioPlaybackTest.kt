package com.lomo.data.media

import com.lomo.domain.model.MediaClass
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.io.path.createTempDirectory

class MixedDirectoryAudioPlaybackTest :
    FunSpec({
        test("qualified recordings cannot borrow the notes folder") {
            runTest {
                val workspace = createTempDirectory("lomo-audio-layout-").toFile()
                val selected = createTempDirectory("lomo-audio-dedicated-").toFile()
                try {
                    workspace.resolve(
                        "media/old.m4a",
                    ).apply {
                        requireNotNull(parentFile).mkdirs()
                        writeText("legacy")
                    }
                    val voice = workspace.resolve(
                        "voice/a.m4a",
                    ).apply {
                        requireNotNull(parentFile).mkdirs()
                        writeText("voice")
                    }
                    val mount = MutableStateFlow(audioMount(workspace.path, selected.path))
                    val player = WorkspaceMediaResolver(mount::value, mockk())
                    player.resolve("media/old.m4a", MediaClass.AUDIO) shouldBe null
                    mount.value = audioMount(workspace.path)
                    player.resolve("voice/a.m4a", MediaClass.AUDIO) shouldBe null
                    mount.value = audioMount(workspace.path, workspace.path)
                    player.resolve("voice/a.m4a", MediaClass.AUDIO) shouldBe voice.path
                } finally {
                    workspace.deleteRecursively()
                    selected.deleteRecursively()
                }
            }
        }
    })
