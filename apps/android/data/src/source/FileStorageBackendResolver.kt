package com.lomo.data.source

import android.content.Context
import com.lomo.data.engine.PlatformDocumentsGateway
import com.lomo.data.local.datastore.LomoDataStore
import com.lomo.domain.usecase.DefaultDispatcherProvider
import com.lomo.domain.usecase.DispatcherProvider
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class FileStorageBackendResolver private constructor(
    private val context: Context,
    private val dataStore: LomoDataStore,
    private val dispatcherProvider: DispatcherProvider,
    documentsProvider: () -> PlatformDocumentsGateway,
) {
    constructor(
        context: Context,
        dataStore: LomoDataStore,
        dispatcherProvider: DispatcherProvider = DefaultDispatcherProvider(),
    ) : this(
        context,
        dataStore,
        dispatcherProvider,
        { com.lomo.data.engine.ContentResolverPlatformDocumentsGateway(context.contentResolver) },
    )

    internal constructor(
        context: Context,
        dataStore: LomoDataStore,
        dispatcherProvider: DispatcherProvider,
        documents: PlatformDocumentsGateway,
    ) : this(context, dataStore, dispatcherProvider, { documents })

    private val documents: PlatformDocumentsGateway by lazy(documentsProvider)
    private val backendCacheMutex = Mutex()
    private var currentMarkdownBackend: MarkdownStorageBackend? = null
    private var currentWorkspaceBackend: WorkspaceConfigBackend? = null
    private var currentRootVfs: WorkspaceVfs? = null
    private var currentRootConfig: StorageRootConfig? = null

    suspend fun markdownBackend(): MarkdownStorageBackend? = backendCacheMutex.withLock {
        resolveRootBackendsLocked()
        currentMarkdownBackend
    }

    suspend fun workspaceBackend(): WorkspaceConfigBackend? = backendCacheMutex.withLock {
        resolveRootBackendsLocked()
        currentWorkspaceBackend
    }

    internal suspend fun rootVfs(): WorkspaceVfs? = backendCacheMutex.withLock {
        resolveRootBackendsLocked()
        currentRootVfs
    }

    internal fun mediaRootAt(location: String): ResolvedMediaRoot = buildResolvedMediaRoot(
        vfs = storageVfs(location),
        context = context,
        dispatcherProvider = dispatcherProvider,
        documentsProvider = { documents },
    )

    private suspend fun resolveRootBackendsLocked() {
        val rootConfig = dataStore.readStorageRootConfig(StorageRootType.MAIN)
        if (currentRootConfig == rootConfig && currentMarkdownBackend != null) {
            return
        }

        val rootVfs = rootConfig.toWorkspaceVfs()
        val backend =
            rootVfs?.let {
                VfsStorageBackend(
                    context = context,
                    rootVfs = it,
                    dispatcherProvider = dispatcherProvider,
                    documentsProvider = { documents },
                )
            }
        currentMarkdownBackend = backend
        currentWorkspaceBackend = backend
        currentRootVfs = rootVfs
        currentRootConfig = rootConfig
    }
}

private fun buildResolvedMediaRoot(
    vfs: WorkspaceVfs,
    context: Context,
    dispatcherProvider: DispatcherProvider,
    documentsProvider: () -> PlatformDocumentsGateway,
): ResolvedMediaRoot = ResolvedMediaRoot(
    backend =
    VfsStorageBackend(
        context = context,
        rootVfs = vfs,
        dispatcherProvider = dispatcherProvider,
        documentsProvider = documentsProvider,
    ),
    vfs = vfs,
)
