package com.lomo.data.testing

import com.lomo.domain.model.DraftId
import com.lomo.domain.model.Memo
import com.lomo.domain.model.MemoCreateAttempt
import com.lomo.domain.model.MemoOperationId
import com.lomo.domain.model.StorageArea
import com.lomo.domain.model.StorageAreaUpdate
import com.lomo.domain.model.StorageLocation
import com.lomo.domain.repository.DirectorySettingsRepository
import com.lomo.domain.repository.EngineReadinessRepository
import com.lomo.domain.repository.MemoMutationRepository
import kotlinx.coroutines.test.runTest
import org.koin.core.Koin
import org.koin.core.module.Module
import java.io.File
import kotlin.io.path.createTempDirectory

/** Real workspace, generated JNI, and the same data modules as the Android application. */
internal fun workspaceTest(overrides: Module? = null, block: suspend Koin.(File) -> Unit) = runTest {
    System.load(checkNotNull(System.getenv("LOMO_TEST_ENGINE")) { "Run data tests with ./kotlin or just dev" })
    val parent = createTempDirectory("lomo library ").toFile()
    try {
        withDataModules(overrides) { block(parent) }
    } finally {
        parent.deleteRecursively()
    }
}

internal suspend fun Koin.openLibrary(notes: File, pictures: File? = null, voice: File? = null) {
    fun location(directory: File): StorageLocation {
        check(directory.isDirectory || directory.mkdirs())
        return StorageLocation(directory.absolutePath)
    }
    val settings = get<DirectorySettingsRepository>()
    settings.applyLocation(StorageAreaUpdate(StorageArea.IMAGE, pictures?.let(::location)))
    settings.applyLocation(StorageAreaUpdate(StorageArea.VOICE, voice?.let(::location)))
    get<EngineReadinessRepository>().activateWorkspace(location(notes), null)
}

internal suspend fun Koin.saveNote(
    content: String,
    date: Long = 1_780_000_000_000L,
    draft: DraftId = DraftId.mint(),
): Memo = get<MemoMutationRepository>().saveMemo(
    MemoCreateAttempt(MemoOperationId.mint(), draft, content, date),
) {}
