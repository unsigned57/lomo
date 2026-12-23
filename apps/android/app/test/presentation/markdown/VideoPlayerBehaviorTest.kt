package com.lomo.app.presentation.markdown

import com.lomo.app.media.AudioPlayerManager
import com.lomo.app.media.VideoMetadataCache
import com.lomo.app.media.VideoPhase
import com.lomo.app.media.VideoPlaybackSession
import com.lomo.app.media.VideoPreview
import com.lomo.app.media.VideoSlot
import com.lomo.app.media.VideoToggleOption
import com.lomo.app.media.resolvePlayback
import com.lomo.app.testing.AppFunSpec
import com.lomo.app.util.isVideoAttachment
import com.lomo.domain.model.MediaClass
import com.lomo.domain.repository.MediaSourceResolver
import com.lomo.domain.usecase.DispatcherProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class VideoPlayerBehaviorTest : AppFunSpec() {
    init {
        test("isVideoAttachment recognizes standard and extended video containers regardless of case or query") {
            "clip.mp4".isVideoAttachment() shouldBe true
            "2026/media/capture.MOV?v=1#t=2".isVideoAttachment() shouldBe true
            "video.m4v".isVideoAttachment() shouldBe true
            "screen.webm".isVideoAttachment() shouldBe true
            "archive.mkv".isVideoAttachment() shouldBe true
            "legacy.3gp".isVideoAttachment() shouldBe true
            "photo.jpg".isVideoAttachment() shouldBe false
            "voice.m4a".isVideoAttachment() shouldBe false
            "note.md".isVideoAttachment() shouldBe false
        }

        test("playback rejects unsupported URI schemes before attempting to resolve an attachment") {
            val resolver = MediaSourceResolver { source, _ -> source }
            resolver.resolvePlayback("ftp://example.com/clip.mp4", MediaClass.VIDEO) shouldBe null
            resolver.resolvePlayback("2026/media/clip.mp4#t=3", MediaClass.VIDEO) shouldBe "2026/media/clip.mp4"
            resolver.resolvePlayback("https://example.com/clip.mp4?token=test", MediaClass.VIDEO) shouldBe
                "https://example.com/clip.mp4?token=test"
        }

        test("playback speed cycling and video timestamp formatting stay consistent") {
            nextPlaybackSpeed(1.0f) shouldBe 1.25f
            nextPlaybackSpeed(2.0f) shouldBe 0.5f
            formatSpeedToken(1.0f) shouldBe "1"
            formatSpeedToken(1.25f) shouldBe "1.25"
            formatSpeedToken(1.5f) shouldBe "1.5"
            formatVideoTime(0L) shouldBe "0:00"
            formatVideoTime(65_000L) shouldBe "1:05"
            formatVideoTime(3_661_000L) shouldBe "1:01:01"
        }

        test("scrolling past remote videos does not open network sources or probe duration") {
            runTest {
                val requests = mutableListOf<String>()
                val media = MediaSourceResolver { source, _ ->
                    requests += source
                    source
                }
                val cache = VideoMetadataCache(media, DispatcherProvider(StandardTestDispatcher(testScheduler))) {
                    requests += it
                    30_000L
                }
                cache.load("https://example.org/movie.mp4") shouldBe VideoPreview.Unavailable
                requests shouldBe emptyList()
            }
        }

        test("an unreadable duration keeps the cover and a missing file can be retried") {
            runTest {
                val source = "images/clip.mp4"
                var available = false
                val media = MediaSourceResolver { _, _ ->
                    if (!available) throw IllegalStateException("mount not ready")
                    "content://selected/clip.mp4"
                }
                val cache = VideoMetadataCache(media, DispatcherProvider(StandardTestDispatcher(testScheduler))) {
                    throw IllegalArgumentException("missing metadata")
                }
                cache.load(source) shouldBe VideoPreview.Unavailable
                available = true
                cache.load(source) shouldBe VideoPreview.Cover("content://selected/clip.mp4", durationMs = null)
            }
        }

        test("video metadata cancellation propagates and never caches an incomplete duration") {
            runTest {
                var reading = true
                val cache = VideoMetadataCache(
                    MediaSourceResolver { source, _ -> source },
                    DispatcherProvider(StandardTestDispatcher(testScheduler)),
                ) {
                    if (reading) throw CancellationException("closed")
                    30_000L
                }
                shouldThrow<CancellationException> { cache.load("media/movie.mp4") }
                reading = false
                cache.load("media/movie.mp4") shouldBe VideoPreview.Cover("media/movie.mp4", 30_000L)
            }
        }

        test("a late preview from the previous library cannot replace a new clip with the same name") {
            runTest {
                val opened = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                var root = "first"
                val session = videoSession(
                    object : MediaSourceResolver {
                        override suspend fun resolve(source: String, kind: MediaClass): String {
                            val uri = "content://$root/$source"
                            if (root == "first" && source == "slow.mp4") {
                                opened.complete(Unit)
                                finish.await()
                            }
                            return uri
                        }
                    },
                )
                session.previews.load("clip.mp4") shouldBe VideoPreview.Cover("content://first/clip.mp4", 30_000L)
                val late = async { session.previews.load("slow.mp4") }
                opened.await()
                session.release()
                root = "next"
                session.previews.peek("clip.mp4") shouldBe null
                session.previews.load("clip.mp4") shouldBe VideoPreview.Cover("content://next/clip.mp4", 30_000L)
                finish.complete(Unit)
                late.await()
                session.previews.load("slow.mp4") shouldBe VideoPreview.Cover("content://next/slow.mp4", 30_000L)
            }
        }

        test("VideoPlaybackSession preserves persisted speed across temporary fast-forward and guards fullscreen") {
            runTest {
                val session = videoSession()
                session.setFullscreen(true)
                session.state.value.isFullscreen shouldBe false

                session.setPlaybackSpeed(1.5f)
                session.state.value.effectiveSpeed shouldBe 1.5f
                session.setTemporarySpeed(2.0f)
                session.state.value.effectiveSpeed shouldBe 2.0f
                session.setTemporarySpeed(null)
                session.state.value.effectiveSpeed shouldBe 1.5f

                session.toggleOption(VideoToggleOption.MUTE)
                session.state.value.isMuted shouldBe true
                session.toggleOption(VideoToggleOption.LOOP)
                session.state.value.isLooping shouldBe true
                session.release()
            }
        }

        test("only the tapped instance owns a video even when two cards share its path") {
            runTest {
                val session = videoSession()
                val first = VideoSlot("media/walk.mp4")
                val second = VideoSlot(first.source)
                session.attach(first)
                session.attach(second)
                session.play(first)
                session.play(second)
                session.detach(first)
                session.state.value.active?.slot shouldBe second
                session.setFullscreen(true)
                session.detach(second)
                session.state.value.isFullscreen shouldBe true
                session.setFullscreen(false)
                session.state.value.active shouldBe null
                session.play(first)
                session.state.value.active shouldBe null
            }
        }

        test("pausing a pending attachment cancels it and retry uses the same card and fullscreen state") {
            runTest {
                var pending = false
                var availableForLookup = false
                val resolver = object : MediaSourceResolver {
                    override suspend fun resolve(source: String, kind: MediaClass): String? {
                        if (availableForLookup) return null
                        pending = true
                        try {
                            awaitCancellation()
                        } finally {
                            pending = false
                        }
                    }
                }
                val session = videoSession(resolver)
                val card = VideoSlot("media/path.mp4")
                session.attach(card)
                session.play(card)
                testScheduler.runCurrent()
                pending shouldBe true
                session.pause()
                testScheduler.runCurrent()
                pending shouldBe false
                session.state.value.active?.phase shouldBe VideoPhase.PAUSED
                availableForLookup = true
                session.setFullscreen(true)
                session.togglePlayPause()
                testScheduler.runCurrent()
                session.state.value.active?.phase shouldBe VideoPhase.FAILED
                availableForLookup = false
                session.togglePlayPause()
                testScheduler.runCurrent()
                session.state.value.isFullscreen shouldBe true
                session.state.value.active?.slot shouldBe card
                session.state.value.active?.phase shouldBe VideoPhase.OPENING
                pending shouldBe true
                session.release()
                testScheduler.runCurrent()
                pending shouldBe false
                session.state.value.active shouldBe null
            }
        }

        test("AudioPlayerManager clamps playback speed and tracks visible cards without leaking counts") {
            val manager = AudioPlayerManager(
                context = mockk(),
                uriResolver = MediaSourceResolver { source, _ -> source },
            )
            manager.setPlaybackSpeed(1.5f)
            manager.playbackSpeed.value shouldBe 1.5f
            manager.setPlaybackSpeed(5.0f)
            manager.playbackSpeed.value shouldBe 2.0f

            val unregisterFirst = manager.registerVisibleCard("voice/a.m4a")
            val unregisterSecond = manager.registerVisibleCard("voice/a.m4a")
            manager.hasVisibleActiveCard.value shouldBe false
            unregisterFirst()
            unregisterSecond()
            manager.hasVisibleActiveCard.value shouldBe false
            manager.release()
        }
    }
}

private fun TestScope.videoSession(resolver: MediaSourceResolver = MediaSourceResolver { source, _ -> source }) =
    VideoPlaybackSession(
        context = mockk(),
        resolver = resolver,
        dispatchers = DispatcherProvider(StandardTestDispatcher(testScheduler)),
        scope = backgroundScope,
        duration = { 30_000L },
        onWillStartPlayback = {},
    )
