package com.lomo.data.engine

import android.content.Intent
import com.lomo.nativebridge.SessionDraftGuardDto
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val SEEDED_IMAGE_COUNT = 96
private val YEAR_DIRECTORY = Regex("[0-9]{4}")

/** Exercise the native two-phase sweep. Only a newly created, unreferenced file may move. */
internal suspend fun EnginePerfProbe.mediaSweep(
    intent: Intent,
    run: String,
    ioDispatcher: CoroutineDispatcher,
): JSONObject = withContext(ioDispatcher) {
    val workspace = requireNotNull(intent.getStringExtra("workspace")) { "media_sweep requires --es workspace" }
    val fixture = prepareDirectFixture(workspace, DirectProbeCorpus.YearlyMedia, ioDispatcher)
    val root = File(workspace).toPath()
    val guardedPaths = seededMedia(root)
    val guard = SessionDraftGuardDto(
        ownerId = run,
        content = guardedPaths.joinToString("\n") { "![[$it]]" },
    )
    val orphan = Files.createTempFile(root.resolve("2020/media"), "lomo-orphan-", ".bin")
    val payload = "lomo-sweep-$run".toByteArray()
    Files.write(orphan, payload)
    val start = System.nanoTime()
    val report = session.withMountedWorkspace(fixture) {
        traceEngineWork("lomoProbeMediaSweep") {
            session.sessionMediaOrphanSweep(null, ULong.MAX_VALUE, listOf(guard))
        }
    }
    val duration = elapsedMs(start)
    check(report.failures.isEmpty() && report.permanentlyDeletedDigests.isEmpty()) {
        "Unexpected sweep failures or permanent deletions: $report"
    }
    check(
        report.candidates == (guardedPaths.size + 1).toULong() &&
            report.protections.map { it.relativePath }.toSet() == guardedPaths && seededMedia(root) == guardedPaths,
    ) {
        "The sweep did not protect the original image set: $report"
    }
    // The logical trash root is routed into this session's private state, never the
    // user-visible year partition. Ask the installed engine for the bound state root.
    val state = session.withMountedWorkspace(fixture) { File(session.syncPrivateStateRoot(workspace)).toPath() }
    val trash = state.resolve(report.movedToTrash.single().trashPath).normalize()
    check(
        trash.parent == state.resolve(".lomo-media-trash") && Files.isDirectory(trash.parent, NOFOLLOW_LINKS) &&
            Files.isRegularFile(trash, NOFOLLOW_LINKS) && Files.notExists(orphan, NOFOLLOW_LINKS) &&
            Files.size(trash) == payload.size.toLong() && Files.readAllBytes(trash).contentEquals(payload),
    ) { "The generated orphan was not recovered in private media trash" }
    okPayload(run, "media_sweep")
        .put("metrics", JSONObject().put("sweep_ms", JSONArray().put(duration)))
        .put("facts", JSONObject().put("protected", guardedPaths.size).put("moved", report.movedToTrash.size))
}

private fun seededMedia(root: Path): Set<String> {
    val year = root.resolve("2020")
    // Reject another year before invoking a sweep over the whole mounted workspace.
    val years = Files.newDirectoryStream(root).use { files ->
        files.filter { it.fileName.toString().matches(YEAR_DIRECTORY) }
    }
    check(years.single() == year && Files.isDirectory(year, NOFOLLOW_LINKS)) { "Unexpected fixture partitions" }
    val images = year.resolve("media")
    check(Files.isDirectory(images, NOFOLLOW_LINKS)) { "Missing benchmark media partition" }
    val expected = (0 until SEEDED_IMAGE_COUNT).map { "2020/media/att-${it.toString().padStart(4, '0')}.jpg" }.toSet()
    val actual = Files.newDirectoryStream(images).use { entries ->
        entries.map { file ->
            check(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Unexpected benchmark entry: $file" }
            root.relativize(file).toString()
        }.toSet()
    }
    check(actual == expected) { "Missing or unexpected benchmark images" }
    return actual
}
