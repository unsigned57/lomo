package com.lomo.data.engine

import com.lomo.nativebridge.ActionEvidence
import com.lomo.nativebridge.ActionOutcome
import com.lomo.nativebridge.ActionResult
import com.lomo.nativebridge.ContentDigest
import com.lomo.nativebridge.DocumentKind
import com.lomo.nativebridge.DocumentMetadata
import com.lomo.nativebridge.EngineFailure
import com.lomo.nativebridge.ExpectedFingerprint
import com.lomo.nativebridge.ListingView
import com.lomo.nativebridge.MetadataPage
import com.lomo.nativebridge.PlatformAction
import com.lomo.nativebridge.PlatformActionOutput
import com.lomo.nativebridge.VerifiedAbsence
import com.lomo.nativebridge.WorkspaceTarget
import com.lomo.nativebridge.WriteMode

/**
 * Executes one platform action against a capability-bound SAF tree or Direct root.
 *
 * Replay returns [ActionOutcome.AlreadySatisfied] only when the independently observed durable
 * postcondition already matches. Mismatched expected fingerprints fail closed without side effects.
 */
internal class AndroidPlatformActionAccess(
    private val registry: CapabilityRegistry,
    private val exchange: ExchangeResolver,
    private val documents: PlatformDocumentsGateway,
    private val directDocuments: DirectRootDocumentsGateway = DirectRootDocumentsGateway(),
    private val mountedPages: SafDirectoryPages = SafDirectoryPages(),
) : PlatformActionAccess {
    override fun executeReadBatch(
        actions: List<PlatformAction>,
        parallel: (List<PlatformAction>) -> List<ActionResult>,
    ): List<ActionResult> {
        val token = actions.map(PlatformAction::readCapabilityToken).distinct().singleOrNull()
            ?: return parallel(actions)
        val grant = try {
            registry.resolve(token)
        } catch (_: CapabilityRegistryException) {
            return parallel(actions)
        }
        val mediaRoots = registry.mediaRoots(token).keys
        if (grant !is SafCapabilityGrant || actions.requiresIndependentRead(mediaRoots)) {
            return parallel(actions)
        }
        val completed = ArrayList<ActionResult>(actions.size)
        // Individual actions preserve the gateway's retry and typed failure boundary.
        // A provider disconnect must never replay a successful prefix.
        val leaseFailure = try {
            documents.withReadBatch(grant.treeUri) { leased ->
                val access = AndroidPlatformActionAccess(registry, exchange, leased, directDocuments, mountedPages)
                for (action in actions) {
                    val outcome = access.execute(action)
                    if (outcome is ActionOutcome.Failed) break
                    completed.add(ActionResult(actionId = action.actionId(), outcome = outcome))
                }
            }
            null
        } catch (error: java.io.IOException) {
            error
        } catch (error: SecurityException) {
            error
        } catch (error: android.os.RemoteException) {
            error
        }
        if (leaseFailure != null) {
            timber.log.Timber.d(leaseFailure, "Retrying remaining reads individually after a provider lease failure")
        }
        if (completed.size == actions.size) return completed
        return completed + parallel(actions.drop(completed.size))
    }

    override fun execute(action: PlatformAction): ActionOutcome = try {
        when (action) {
            is PlatformAction.Stat -> observe(action.capabilityToken, action.target, SnapshotDigestMode.CONTENT)

            is PlatformAction.Inspect ->
                observe(action.capabilityToken, action.target, SnapshotDigestMode.METADATA_ONLY)

            is PlatformAction.ListChildren -> executeList(action)

            is PlatformAction.EnsureDirectory -> executeEnsureDirectory(action)

            is PlatformAction.ReadToExchange -> executeReadToExchange(action)

            is PlatformAction.Read -> executeRead(action)

            is PlatformAction.WriteFromExchange -> executeWriteFromExchange(action)

            is PlatformAction.ArtifactWrite -> executeArtifactWrite(action)

            is PlatformAction.Move -> executeMove(action)

            is PlatformAction.Delete -> executeDelete(action)
        }
    } catch (error: CapabilityRegistryException) {
        ActionOutcome.Failed(error.toFailure())
    } catch (error: DirectRootAccessException) {
        ActionOutcome.Failed(error.toFailure())
    } catch (error: ExchangeResolverException) {
        ActionOutcome.Failed(error.toFailure())
    } catch (error: PlatformActionAccessException) {
        ActionOutcome.Failed(error.toFailure())
    } catch (error: SecurityException) {
        ActionOutcome.Failed(
            EngineFailure(
                category = "permission",
                code = "saf_grant_revoked",
                retryDisposition = "after_user_action",
                operationId = null,
                jobId = null,
                diagnostic = error.message ?: "SAF permission is no longer available",
            ),
        )
    } catch (error: java.io.FileNotFoundException) {
        ActionOutcome.Failed(
            notFound(error.message ?: "Document provider reports the target absent").toFailure(),
        )
    } catch (error: android.os.RemoteException) {
        ActionOutcome.Failed(
            EngineFailure(
                category = "storage",
                code = "platform_provider_disconnected",
                retryDisposition = "transient",
                operationId = null,
                jobId = null,
                diagnostic = error.message ?: "Document provider binder connection was lost",
            ),
        )
    } catch (error: java.io.IOException) {
        ActionOutcome.Failed(
            PlatformActionAccessException(
                category = "storage",
                code = "platform_io_error",
                diagnostic = error.message ?: "Document provider I/O failed",
            ).toFailure(),
        )
    }

    private fun observe(capability: String, target: WorkspaceTarget, digest: SnapshotDigestMode): ActionOutcome {
        val snapshot = boundTree(capability).stat(target, digest)
            ?: throw notFound("Target document is absent")
        return ActionOutcome.Applied(PlatformActionOutput.Stat(metadata = snapshot.toMetadata()))
    }

    private fun executeList(action: PlatformAction.ListChildren): ActionOutcome {
        val tree = when (action.view) {
            ListingView.WORKSPACE -> boundTree(action.capabilityToken)
            ListingView.NOTES -> treeFor(registry.resolve(action.capabilityToken))
        }
        if (action.pageSize !in 1u..MAX_METADATA_PAGE_SIZE) {
            throw PlatformActionAccessException(
                category = "resource_limit",
                code = "invalid_page_size",
                diagnostic = "page size must be within 1..=512",
            )
        }
        val page = tree.listChildren(action.target, action.cursor, action.pageSize)
        val violation =
            when {
                // An unreadable directory must not be reported as an empty one: a scan would delete
                // every memo the provider simply failed to enumerate.
                page.incomplete ->
                    PlatformActionAccessException(
                        category = "storage",
                        code = "metadata_enumeration_incomplete",
                        diagnostic = "Directory could not be fully enumerated: ${action.target.listingLabel()}",
                    )

                page.items.size > action.pageSize.toInt() ->
                    PlatformActionAccessException(
                        category = "resource_limit",
                        code = "metadata_page_limit_exceeded",
                        diagnostic = "metadata page exceeded the requested page size",
                    )

                else -> null
            }
        if (violation != null) {
            throw violation
        }
        return ActionOutcome.Applied(
            PlatformActionOutput.Listed(
                page =
                MetadataPage(
                    items = page.items.map { it.toMetadata() },
                    nextCursor = page.nextCursor,
                ),
            ),
        )
    }

    private fun executeEnsureDirectory(action: PlatformAction.EnsureDirectory): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.path)
        // The probe only answers "is there a directory at this path" — content bytes are
        // irrelevant to a directory, so the observation stays metadata-only.
        val existing = tree.stat(WorkspaceTarget.Relative(action.path), SnapshotDigestMode.METADATA_ONLY)
        if (existing != null && existing.kind == DocumentKind.DIRECTORY) {
            return ActionOutcome.AlreadySatisfied(
                PlatformActionOutput.DirectoryReady(metadata = existing.toMetadata()),
            )
        }
        val created = tree.ensureDirectory(action.path)
        return ActionOutcome.Applied(
            PlatformActionOutput.DirectoryReady(metadata = created.toMetadata()),
        )
    }

    private fun executeReadToExchange(action: PlatformAction.ReadToExchange): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.path)
        // Validate exchange token before any SAF I/O.
        exchange.resolveFile(action.exchangeToken)
        return tree.readStream(action.path, action.documentHandle) { snapshot, input ->
            val artifact = exchange.writeStreaming(action.exchangeToken, input) { staged ->
                val observed = snapshot.copy(digest = staged.digest, length = staged.length)
                val expected = action.expectedSource
                if (expected is ExpectedFingerprint.Match && observed.toEvidence() != expected.evidence) {
                    throw postconditionMismatch("Source fingerprint does not match the expected postcondition")
                }
            }
            ActionOutcome.Applied(
                PlatformActionOutput.ReadToExchange(
                    sourceMetadata = snapshot.copy(digest = artifact.digest, length = artifact.length).toMetadata(),
                    artifact = artifact,
                ),
            )
        }
    }

    /**
     * Direct read for session document I/O: verified bytes return inside the output instead of
     * staging an exchange artifact, so a logical read is a single provider pass.
     */
    private fun executeRead(action: PlatformAction.Read): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.path)
        val handle = tree.openRead(action.path)
        if (handle.snapshot.kind != DocumentKind.FILE) {
            throw PlatformActionAccessException(
                category = "validation",
                code = "document_not_file",
                diagnostic = "Read requires a file target",
            )
        }
        when (val expected = action.expectedSource) {
            is ExpectedFingerprint.Absent -> Unit

            is ExpectedFingerprint.Match -> {
                if (handle.snapshot.toEvidence() != expected.evidence) {
                    throw postconditionMismatch(
                        "Source fingerprint does not match the expected postcondition",
                    )
                }
            }
        }
        return ActionOutcome.Applied(
            PlatformActionOutput.Read(
                sourceMetadata = handle.snapshot.toMetadata(),
                bytes = handle.bytes,
            ),
        )
    }

    private fun executeWriteFromExchange(action: PlatformAction.WriteFromExchange): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.path)
        val exchangeFile = exchange.resolveFile(action.artifact.token)
        if (!exchangeFile.isFile) {
            throw PlatformActionAccessException(
                category = "storage",
                code = "exchange_artifact_missing",
                diagnostic = "Exchange artifact is missing",
            )
        }
        val local = exchange.digestArtifact(action.artifact.token)
        if (local.length != action.artifact.length || local.digest != action.artifact.digest) {
            throw PlatformActionAccessException(
                category = "validation",
                code = "exchange_artifact_mismatch",
                diagnostic = "Exchange artifact length/digest does not match the action",
            )
        }
        // Postcondition arbitration rides on the write's own live observation — the tree
        // resolves the chain once, checks satisfied/conflict there, and writes in the same pass.
        val outcome =
            tree.writeFromExchange(
                path = action.path,
                // behavior-contract: full-load-ok: complete payload required for parse/hash
                bytes = exchangeFile.readBytes(),
                mode = action.mode,
                mimeType = "application/octet-stream",
            ) { existing ->
                PlatformActionPostconditions.alreadySatisfiedWrite(action, existing)
                    ?: run {
                        PlatformActionPostconditions.assertWritePostcondition(action, existing)
                        null
                    }
            }
        return when (outcome) {
            is WriteOutcome.Satisfied -> outcome.outcome

            is WriteOutcome.Written ->
                ActionOutcome.Applied(
                    PlatformActionOutput.WriteComplete(metadata = outcome.snapshot.toMetadata()),
                )
        }
    }

    private fun executeArtifactWrite(action: PlatformAction.ArtifactWrite): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.path)
        // The staged source lives outside the capability root by contract; its declared
        // length and digest are re-verified at the write receipt, never trusted.
        val sourceFile = java.io.File(action.source.path)
        if (!sourceFile.isFile || sourceFile.length().toULong() != action.source.length) {
            throw PlatformActionAccessException(
                category = "storage",
                code = "artifact_source_missing",
                diagnostic = "staged artifact source is missing or disagrees with the frozen length",
            )
        }
        val outcome =
            tree.writeFromFile(
                path = action.path,
                source = sourceFile,
                mimeType = "application/octet-stream",
            ) { existing ->
                PlatformActionPostconditions.classifyArtifactWrite(action, existing)
            }
        return when (outcome) {
            is WriteOutcome.Satisfied -> outcome.outcome

            is WriteOutcome.Written -> {
                val written = outcome.snapshot
                if (written.digest != action.source.digest || written.length != action.source.length) {
                    throw PlatformActionAccessException(
                        category = "conflict",
                        code = "write_postcondition_mismatch",
                        diagnostic = "artifact write receipt differs from the declared source",
                    )
                }
                ActionOutcome.Applied(
                    PlatformActionOutput.WriteComplete(metadata = written.toMetadata()),
                )
            }
        }
    }

    private fun executeMove(action: PlatformAction.Move): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.source)
        validateWorkspacePath(action.target)
        // Expected-fingerprint arbitration compares full evidence including the digest, so
        // both sides are content-verified observations.
        val source = tree.stat(WorkspaceTarget.Relative(action.source), SnapshotDigestMode.CONTENT)
        val target = tree.stat(WorkspaceTarget.Relative(action.target), SnapshotDigestMode.CONTENT)
        PlatformActionPostconditions.alreadySatisfiedMove(action, source, target)?.let { return it }
        PlatformActionPostconditions.assertMovePrecondition(action, source, target)
        val moved = tree.move(action.source, action.target)
        return ActionOutcome.Applied(PlatformActionOutput.MoveComplete(metadata = moved.toMetadata()))
    }

    private fun executeDelete(action: PlatformAction.Delete): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.path)
        val existing = tree.stat(WorkspaceTarget.Relative(action.path), SnapshotDigestMode.CONTENT)
        if (existing == null) {
            // Durable postcondition for delete is absence.
            val fingerprint =
                when (val expected = action.expectedTarget) {
                    is ExpectedFingerprint.Match -> expected.evidence.fingerprint
                    is ExpectedFingerprint.Absent -> absenceFingerprint(action.path)
                }
            return ActionOutcome.AlreadySatisfied(
                PlatformActionOutput.DeleteComplete(
                    absence =
                    VerifiedAbsence(
                        target = WorkspaceTarget.Relative(action.path),
                        fingerprint = fingerprint,
                    ),
                ),
            )
        }
        when (val expected = action.expectedTarget) {
            is ExpectedFingerprint.Absent -> Unit

            is ExpectedFingerprint.Match -> {
                if (existing.toEvidence() != expected.evidence) {
                    throw postconditionMismatch("Delete target fingerprint mismatch")
                }
            }
        }
        tree.delete(action.path)
        val fingerprint =
            when (val expected = action.expectedTarget) {
                is ExpectedFingerprint.Match -> expected.evidence.fingerprint
                is ExpectedFingerprint.Absent -> deletedFingerprint(action.path)
            }
        return ActionOutcome.Applied(
            PlatformActionOutput.DeleteComplete(
                absence =
                VerifiedAbsence(
                    target = WorkspaceTarget.Relative(action.path),
                    fingerprint = fingerprint,
                ),
            ),
        )
    }

    private fun boundTree(token: String): BoundDocumentTree {
        val root = treeFor(registry.resolve(token))
        val media = registry.mediaRoots(token).mapValues { (_, grant) -> treeFor(grant) }
        return if (media.isEmpty()) root else MediaRootDocumentTree(root, media, token, mountedPages)
    }

    private fun treeFor(grant: RootCapabilityGrant): BoundDocumentTree = when (grant) {
        is SafCapabilityGrant -> SafBoundDocumentTree(documents, grant.treeUri)
        is DirectCapabilityGrant -> DirectBoundDocumentTree(directDocuments, grant)
    }
}

internal interface BoundDocumentTree {
    fun stat(target: WorkspaceTarget, digest: SnapshotDigestMode): PlatformDocumentSnapshot?

    fun listChildren(target: WorkspaceTarget, cursor: String?, pageSize: UInt): PlatformMetadataPage

    fun ensureDirectory(path: String): PlatformDocumentSnapshot

    fun openRead(path: String): PlatformReadHandle

    fun <T> readStream(path: String, documentHandle: String?, consume: DocumentStreamReader<T>): T

    fun writeFromExchange(
        path: String,
        bytes: ByteArray,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome

    fun writeFromFile(path: String, source: java.io.File, mimeType: String?, arbitrate: WriteArbitration): WriteOutcome

    fun move(source: String, target: String): PlatformDocumentSnapshot

    fun moveTo(source: String, targetTree: BoundDocumentTree, target: String): PlatformDocumentSnapshot

    fun delete(path: String)
}

private class SafBoundDocumentTree(private val documents: PlatformDocumentsGateway, private val treeUri: String) :
    BoundDocumentTree {
    override fun stat(target: WorkspaceTarget, digest: SnapshotDigestMode): PlatformDocumentSnapshot? =
        documents.stat(treeUri, target, digest)

    override fun listChildren(target: WorkspaceTarget, cursor: String?, pageSize: UInt): PlatformMetadataPage =
        documents.listChildren(treeUri, target, cursor, pageSize)

    override fun ensureDirectory(path: String): PlatformDocumentSnapshot = documents.ensureDirectory(treeUri, path)

    override fun openRead(path: String): PlatformReadHandle = documents.openRead(treeUri, path)

    override fun <T> readStream(path: String, documentHandle: String?, consume: DocumentStreamReader<T>): T =
        documents.readStream(treeUri, path, documentHandle, consume)

    override fun writeFromExchange(
        path: String,
        bytes: ByteArray,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = documents.writeFromExchange(treeUri, path, bytes, mode, mimeType, arbitrate)

    override fun writeFromFile(
        path: String,
        source: java.io.File,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = documents.writeFromFile(treeUri, path, source, mimeType, arbitrate)

    override fun move(source: String, target: String): PlatformDocumentSnapshot =
        documents.move(treeUri, source, target)

    override fun moveTo(source: String, targetTree: BoundDocumentTree, target: String): PlatformDocumentSnapshot {
        if (targetTree !is SafBoundDocumentTree ||
            java.net.URI(treeUri).rawAuthority != java.net.URI(targetTree.treeUri).rawAuthority
        ) {
            throw incompatibleMoveRoots()
        }
        return documents.move(treeUri, source, target, targetTree.treeUri)
    }

    override fun delete(path: String) = documents.delete(treeUri, path)
}

private class DirectBoundDocumentTree(
    private val documents: DirectRootDocumentsGateway,
    private val binding: DirectCapabilityGrant,
) : BoundDocumentTree {
    private val grant: DirectCapabilityGrant
        get() {
            if (binding.directoryAtBind) return binding
            throw PlatformActionAccessException(
                category = "storage",
                code = "media_root_unavailable",
                diagnostic = "The selected attachment directory was unavailable at mount",
                retryDisposition = "after_user_action",
            )
        }

    override fun stat(target: WorkspaceTarget, digest: SnapshotDigestMode): PlatformDocumentSnapshot? =
        documents.stat(grant, target, digest)

    override fun listChildren(target: WorkspaceTarget, cursor: String?, pageSize: UInt): PlatformMetadataPage =
        documents.listChildren(grant, target, cursor, pageSize)

    override fun ensureDirectory(path: String): PlatformDocumentSnapshot = documents.ensureDirectory(grant, path)

    override fun openRead(path: String): PlatformReadHandle = documents.openRead(grant, path)

    override fun <T> readStream(path: String, documentHandle: String?, consume: DocumentStreamReader<T>): T =
        documents.readStream(grant, path, documentHandle, consume)

    override fun writeFromExchange(
        path: String,
        bytes: ByteArray,
        mode: WriteMode,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = documents.writeFromExchange(grant, path, bytes, mode, mimeType, arbitrate)

    override fun writeFromFile(
        path: String,
        source: java.io.File,
        mimeType: String?,
        arbitrate: WriteArbitration,
    ): WriteOutcome = documents.writeFromFile(grant, path, source, mimeType, arbitrate)

    override fun move(source: String, target: String): PlatformDocumentSnapshot = documents.move(grant, source, target)

    override fun moveTo(source: String, targetTree: BoundDocumentTree, target: String): PlatformDocumentSnapshot {
        if (targetTree !is DirectBoundDocumentTree) throw incompatibleMoveRoots()
        return documents.move(grant, source, target, targetTree.grant)
    }

    override fun delete(path: String) = documents.delete(grant, path)
}

internal fun PlatformDocumentSnapshot.toMetadata(): DocumentMetadata = DocumentMetadata(
    target = target,
    documentHandle = documentId,
    kind = kind,
    mimeType = mimeType,
    evidence = toEvidence(),
    modifiedAtMs = lastModifiedEpochMillis.takeUnless { it == 0L },
)

internal fun PlatformDocumentSnapshot.toEvidence(): ActionEvidence = ActionEvidence(
    length = length,
    digest =
    digest?.let { ContentDigest.Verified(it) } ?: ContentDigest.Unknown,
    fingerprint =
    PlatformActionEvidence.fingerprint(
        documentId = documentId,
        lastModifiedEpochMillis = lastModifiedEpochMillis,
        length = length,
    ),
)

private fun validateWorkspacePath(path: String) {
    if (!isValidWorkspacePath(path)) {
        throw PlatformActionAccessException(
            category = "validation",
            code = "invalid_workspace_path",
            diagnostic = "workspace path must be a bounded canonical relative UTF-8 path",
        )
    }
}

internal fun isValidWorkspacePath(path: String): Boolean {
    if (path.isEmpty() || path.length > MAX_WORKSPACE_PATH_BYTES) return false
    if (path.startsWith('/') || path.contains('\\')) return false
    if (path.length >= 2 && path[1] == ':') return false
    if (path.any { it.isISOControl() }) return false
    return path.split('/').none { segment ->
        segment.isEmpty() || segment == "." || segment == ".." || segment.length > MAX_PATH_SEGMENT_BYTES
    }
}

private fun notFound(diagnostic: String): PlatformActionAccessException = PlatformActionAccessException(
    category = "storage",
    code = "document_not_found",
    diagnostic = diagnostic,
)

internal fun postconditionMismatch(diagnostic: String): PlatformActionAccessException = PlatformActionAccessException(
    category = "conflict",
    code = "platform_postcondition_mismatch",
    diagnostic = diagnostic,
)

private fun absenceFingerprint(path: String): String = "absent.${path.sha256Hex().take(FINGERPRINT_SHORT_HEX_LENGTH)}"

private fun deletedFingerprint(path: String): String = "deleted.${path.sha256Hex().take(FINGERPRINT_SHORT_HEX_LENGTH)}"

private const val MAX_METADATA_PAGE_SIZE = 512u
private const val MAX_WORKSPACE_PATH_BYTES = 4096
private const val MAX_PATH_SEGMENT_BYTES = 255
private const val FINGERPRINT_SHORT_HEX_LENGTH = 40
private const val MAX_LISTING_DIAGNOSTIC_CHARS = 160

internal class PlatformActionAccessException(
    val category: String,
    val code: String,
    val diagnostic: String,
    private val retryDisposition: String = when (category) {
        "conflict", "permission" -> "after_user_action"
        "timeout" -> "transient"
        else -> "never"
    },
) : RuntimeException("$code: $diagnostic") {
    fun toFailure(): EngineFailure = EngineFailure(
        category = category,
        code = code,
        retryDisposition = retryDisposition,
        operationId = null,
        jobId = null,
        diagnostic = diagnostic,
    )
}

internal fun WorkspaceTarget.listingLabel(): String = when (this) {
    WorkspaceTarget.Root -> "root"
    is WorkspaceTarget.Relative -> path.take(MAX_LISTING_DIAGNOSTIC_CHARS)
}

private fun String.sha256Hex(): String = toByteArray(Charsets.UTF_8).sha256Hex()

private fun incompatibleMoveRoots() = PlatformActionAccessException(
    category = "validation",
    code = "incompatible_move_roots",
    diagnostic = "Atomic moves require roots served by the same storage backend",
)
