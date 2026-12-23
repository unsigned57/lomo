package com.lomo.data.source

import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.engine.storageDirectoryIdentity
import com.lomo.domain.usecase.DispatcherProvider
import java.io.File

internal val MEDIA_PRIVATE_DIRECTORIES =
    setOf(".git", ".lomo", ".lomo-media-stage", ".lomo-media-trash", ".lomo-media-delete-intents")

private const val MAX_PROVIDER_READS = 4

internal fun interface MediaStorageDataSource {
    suspend fun visitImageFiles(selection: MediaStorageSelection, visit: (String, String) -> Unit)
}

internal class FileMediaStorageDataSource(
    private val documents: PlatformDocumentsGateway,
    dispatchers: DispatcherProvider,
    private val classifier: AttachmentNameClassifier = NativeAttachmentNameClassifier,
) : MediaStorageDataSource {
    private val io = dispatchers.io
    private val providerIo = io.limitedParallelism(MAX_PROVIDER_READS)

    override suspend fun visitImageFiles(selection: MediaStorageSelection, visit: (String, String) -> Unit) {
        val location = selection.imageLocation ?: return
        val root = if (selection.yearly) MediaInventoryRoot.WorkspaceMedia else MediaInventoryRoot.SelectedDirectory
        val shared = selection.yearly || selection.workspaceLocation?.let {
            storageDirectoryIdentity(it) == storageDirectoryIdentity(location)
        } == true
        val emit: (String, String) -> Unit = if (shared) visit else { path, uri -> visit("images/$path", uri) }
        if (isContentStorageUri(location)) {
            visitSafImages(location, root, documents, providerIo, classifier, emit)
        } else {
            visitDirectImages(File(location), root, io, classifier, emit)
        }
    }
}
