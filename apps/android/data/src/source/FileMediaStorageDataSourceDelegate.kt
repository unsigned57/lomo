package com.lomo.data.source

class FileMediaStorageDataSourceDelegate(private val backendResolver: FileStorageBackendResolver) :
    MediaStorageDataSource {
    override suspend fun visitImageFiles(selection: MediaStorageSelection, visit: (String, String) -> Unit) {
        val imageLocation = selection.imageLocation
        if (imageLocation == null) {
            val workspaceLocation = selection.workspaceLocation?.trim().orEmpty()
            if (workspaceLocation.isEmpty()) return
            backendResolver.mediaRootAt(
                workspaceLocation,
            ).backend.visitImageFiles(MediaInventoryRoot.WorkspaceMedia, visit)
            return
        }
        val workspace = selection.workspaceLocation?.let(backendResolver::mediaRootAt)
        val selected = backendResolver.mediaRootAt(imageLocation)
        val sameAsWorkspace = workspace != null && selected.vfs.sameDirectoryAs(workspace.vfs)
        selected.backend.visitImageFiles { path, location ->
            visit(if (sameAsWorkspace) path else "images/$path", location)
        }
    }
}
