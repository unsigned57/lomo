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
    override fun refreshWorkspaceRoot(capability: String, root: String) {
        val grant = registry.resolve(capability)
        require(grant is DirectCapabilityGrant && grant.canonicalRoot.path == root) {
            "Restore must stay within the selected Direct workspace"
        }
        check(grant.hasSameBindingAs(DirectCapabilityGrant.bind(capability, grant.canonicalRoot))) {
            "The restored workspace is no longer a directory at the selected path"
        }
        mountedPages.clear()
    }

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
            is PlatformAction.Stat -> boundTree(
                action.capabilityToken,
            ).observe(action.target, SnapshotDigestMode.CONTENT)

            is PlatformAction.Inspect ->
                boundTree(action.capabilityToken).observe(action.target, SnapshotDigestMode.METADATA_ONLY)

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

    private fun listingTree(action: PlatformAction.ListChildren): BoundDocumentTree = when (action.view) {
        ListingView.WORKSPACE -> boundTree(action.capabilityToken)

        ListingView.NOTES -> {
            val target = action.target as? WorkspaceTarget.Relative
            if (target != null && !registry.permitsPath(action.capabilityToken, target.path)) {
                throw notFound("Attachment directory not selected")
            }
            treeFor(registry.resolve(action.capabilityToken))
        }
    }

    private fun executeList(action: PlatformAction.ListChildren): ActionOutcome {
        val tree = listingTree(action)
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
        // A shadowed physical directory cannot be opened by its logical name:
        // later reads would address the external grant. Keep it out of notes walks.
        val mounted = registry.mediaRoots(action.capabilityToken)
        val items = page.items.filterNot { item ->
            val path = (item.target as? WorkspaceTarget.Relative)?.path ?: return@filterNot false
            (action.view == ListingView.NOTES && path in mounted) ||
                !registry.permitsPath(action.capabilityToken, path)
        }
        return ActionOutcome.Applied(
            PlatformActionOutput.Listed(
                page =
                MetadataPage(
                    items = items.map { it.toMetadata() },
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
        return tree.publish(action.path, exchange.exchangeSource(action.artifact), action.mode) { existing ->
            PlatformActionPostconditions.alreadySatisfiedWrite(action, existing)
                ?: run {
                    PlatformActionPostconditions.assertWritePostcondition(action, existing)
                    null
                }
        }
    }

    private fun executeArtifactWrite(action: PlatformAction.ArtifactWrite): ActionOutcome {
        val tree = boundTree(action.capabilityToken)
        validateWorkspacePath(action.path)
        val mode = when (action.expectedTarget) {
            ExpectedFingerprint.Absent -> WriteMode.CREATE
            is ExpectedFingerprint.Match -> WriteMode.REPLACE
        }
        return tree.publish(action.path, exchange.stagedSource(action.source), mode) { existing ->
            PlatformActionPostconditions.classifyArtifactWrite(action, existing)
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
        return if (!registry.hasMediaPolicy(token)) {
            root
        } else {
            MediaRootDocumentTree(root, media, token, mountedPages) { registry.permitsPath(token, it) }
        }
    }

    private fun treeFor(grant: RootCapabilityGrant): BoundDocumentTree = grant.openTree(documents, directDocuments)
}

private fun BoundDocumentTree.publish(
    path: String,
    source: DocumentPayload,
    mode: WriteMode,
    arbitrate: WriteArbitration,
): ActionOutcome = when (val result = write(path, source, mode, "application/octet-stream", arbitrate)) {
    is WriteOutcome.Satisfied -> result.outcome

    is WriteOutcome.Written -> {
        val written = result.snapshot
        if (written.digest != source.expected.digest || written.length != source.expected.length) {
            throw PlatformActionAccessException(
                "conflict",
                "write_postcondition_mismatch",
                "Write receipt differs from the declared source",
            )
        }
        ActionOutcome.Applied(PlatformActionOutput.WriteComplete(metadata = written.toMetadata()))
    }
}

private fun BoundDocumentTree.observe(target: WorkspaceTarget, digest: SnapshotDigestMode): ActionOutcome {
    val snapshot = stat(target, digest)
        ?: throw notFound("Target document is absent")
    return ActionOutcome.Applied(PlatformActionOutput.Stat(metadata = snapshot.toMetadata()))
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
