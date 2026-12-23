package com.lomo.data.engine

import com.lomo.domain.model.markdown.MarkdownRenderDocument
import com.lomo.nativebridge.PlatformBatchHost
import com.lomo.nativebridge.SessionOpenResult

internal class WorkspaceRenderBoundaryException(val code: String, message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

internal interface WorkspaceNativeAdapter :
    com.lomo.data.engine.lan.LanNativeBridge,
    com.lomo.data.engine.store.StoreNativeBridge,
    SessionNativeBridge,
    com.lomo.data.engine.media.MediaNativeBridge,
    com.lomo.data.engine.archive.ArchiveNativeBridge {
    fun renderMarkdown(
        content: String,
        schemaVersion: UInt = MarkdownRenderDocument.SCHEMA_VERSION,
    ): MarkdownRenderDocument
}

/** Raw byte ranges and bridge DTOs stay behind the session’s domain operations. */
internal interface WorkspaceTextPort {
    fun sessionFormatMemoReference(request: com.lomo.nativebridge.SessionReferenceRequest): String

    fun sessionMemoReferences(memoId: String, link: String?, offset: UInt): com.lomo.nativebridge.SessionReferencePage
}

/** One native handle carrying engine lifecycle and workspace/store/media/archive capabilities. */
internal interface WorkspaceNativeEnginePort :
    NativeEnginePort,
    WorkspaceNativeAdapter,
    WorkspaceLibraryBridge,
    WorkspaceTextPort,
    WorkspaceLayoutAccess,
    WorkspaceMediaSyncBridge {
    fun openWorkspaceSession(
        host: PlatformBatchHost,
        timeZone: String,
        dateFormat: String,
        mediaStageRoot: String,
    ): SessionOpenResult

    override fun workspaceLayoutMigrationProgress(): com.lomo.nativebridge.WorkspaceLayoutMigrationProgressDto

    fun migrateWorkspaceLayout(availableBytes: ULong?): ULong

    fun usesYearlyFolders(): Boolean
}
