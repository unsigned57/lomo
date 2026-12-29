package com.lomo.data.engine

import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.model.WorkspaceMount
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Private roots staged by the host for a single kind of device measurement. */
internal enum class DirectProbeCorpus(val directory: String) {
    Documents("lomo-perf-direct"),
    Conflicts("lomo-perf-conflict"),
    YearlyMedia("lomo-perf-sweep"),
}

internal suspend fun EnginePerfProbe.prepareDirectFixture(
    workspace: String,
    corpus: DirectProbeCorpus,
    ioDispatcher: CoroutineDispatcher,
): WorkspaceMount = withContext(ioDispatcher) {
    check(session.mount.value.location == StorageLocation(workspace)) {
        "Direct probe requires the currently mounted workspace"
    }
    val fixture = context.filesDir.toPath().resolve(corpus.directory)
    val requested = File(workspace).toPath()
    check(
        requested.fileName == fixture.fileName && Files.isDirectory(requested, LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(fixture, LinkOption.NOFOLLOW_LINKS) &&
            Files.isSameFile(requested, fixture),
    ) {
        "Direct probe requires the private Direct benchmark directory"
    }
    val marker = fixture.resolve(".lomo-benchmark")
    check(
        Files.isRegularFile(
            marker,
            LinkOption.NOFOLLOW_LINKS,
        ) && marker.toFile().readText().trim() == "lomo-benchmark-v1",
    ) {
        "Direct probe requires a staged benchmark corpus"
    }
    val initial = requireReadySession()
    check(initial.location == StorageLocation(workspace)) { "Direct fixture switched during validation" }
    when (corpus) {
        DirectProbeCorpus.YearlyMedia -> {
            check(
                initial.attachments.yearly && initial.attachments.images == initial.location &&
                    initial.attachments.recordings == initial.location,
            ) {
                "Media sweep requires a year-partitioned fixture"
            }
            initial
        }

        DirectProbeCorpus.Documents, DirectProbeCorpus.Conflicts -> isolateSyncDocuments(initial)
    }
}

// Manual media grants survive a note-directory switch. A document-only sync must not
// enumerate any previous gallery or recording directory during a cycle.
private suspend fun EnginePerfProbe.isolateSyncDocuments(initial: WorkspaceMount): WorkspaceMount {
    check(!initial.attachments.yearly) { "The sync fixture must use flat journals" }
    if (initial.attachments.images != null) {
        switchRoot.updateMediaLocation(StorageAreaUpdate(StorageArea.IMAGE, null))
    }
    if (initial.attachments.recordings != null) {
        switchRoot.updateMediaLocation(StorageAreaUpdate(StorageArea.VOICE, null))
    }
    val mount = requireReadySession()
    check(
        mount.location == initial.location && mount.attachments.images == null && mount.attachments.recordings == null,
    ) { "Sync probe could not isolate the private corpus" }
    return mount
}
