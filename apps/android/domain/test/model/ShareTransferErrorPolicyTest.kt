package com.lomo.domain.model

import com.lomo.domain.testing.DomainFunSpec
import io.kotest.matchers.shouldBe

class ShareTransferErrorPolicyTest : DomainFunSpec() {
    init {
        test("transfer errors retain the affected files, device and useful failure detail") {
            val unresolved = ShareTransferErrorPolicy.missingAttachments(2)
            unresolved.code shouldBe ShareTransferErrorCode.ATTACHMENT_RESOLVE_FAILED
            unresolved.missingAttachmentCount shouldBe 2
            val refused = ShareTransferErrorPolicy.transferRejected("Pixel")
            refused.code shouldBe ShareTransferErrorCode.TRANSFER_REJECTED
            refused.deviceName shouldBe "Pixel"
            val failure = ShareTransferErrorPolicy.protocolFailed("Pixel", "  opaque ")
            failure.code shouldBe ShareTransferErrorCode.PROTOCOL_FAILED
            failure.deviceName shouldBe "Pixel"
            failure.detail shouldBe "opaque"
            ShareTransferErrorPolicy.protocolFailed(null, null).detail shouldBe null
        }

        test("engine failures keep wire code and disposition while mapping to distinct buckets") {
            fun failure(category: EngineFailureCategory, code: String, diagnostic: String = "diag") =
                EngineCommandFailure(
                    category = category,
                    code = code,
                    retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
                    operationId = null,
                    jobId = null,
                    diagnostic = diagnostic,
                )

            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.AUTHENTICATION, "lan_peer_revoked"),
                "Pixel",
            ) shouldBe ShareTransferError(
                code = ShareTransferErrorCode.PEER_REVOKED,
                detail = "diag",
                deviceName = "Pixel",
                engineCode = "lan_peer_revoked",
                retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
            )
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.PERMISSION, "lan_approval_expired"),
                null,
            ).code shouldBe ShareTransferErrorCode.APPROVAL_EXPIRED
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.AUTHENTICATION, "lan_session_signature_invalid"),
                null,
            ).code shouldBe ShareTransferErrorCode.AUTHENTICATION_FAILED
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.STORAGE, "lan_journal_write_failed"),
                null,
            ).code shouldBe ShareTransferErrorCode.STORAGE_FAILED
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.CORRUPTION, "lan_record_checksum_mismatch"),
                null,
            ).code shouldBe ShareTransferErrorCode.STORAGE_FAILED
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.NETWORK, "lan_connect_failed"),
                null,
            ).code shouldBe ShareTransferErrorCode.CONNECTION_FAILED
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.CANCELLED, "lan_session"),
                null,
            ).code shouldBe ShareTransferErrorCode.TRANSFER_CANCELLED
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.PERMISSION, "lan_batch_rejected"),
                null,
            ).code shouldBe ShareTransferErrorCode.TRANSFER_REJECTED
            ShareTransferErrorPolicy.fromEngineFailure(
                failure(EngineFailureCategory.INTERNAL, "lan_unknown_future_code"),
                null,
            ) shouldBe ShareTransferError(
                code = ShareTransferErrorCode.PROTOCOL_FAILED,
                detail = "diag",
                engineCode = "lan_unknown_future_code",
                retryDisposition = EngineRetryDisposition.AFTER_USER_ACTION,
            )
        }

        test("wire refusal codes classify into buckets without losing the raw code") {
            ShareTransferErrorPolicy.refusal("lan_batch_rejected", "Pixel") shouldBe ShareTransferError(
                code = ShareTransferErrorCode.TRANSFER_REJECTED,
                detail = "lan_batch_rejected",
                deviceName = "Pixel",
                engineCode = "lan_batch_rejected",
            )
            ShareTransferErrorPolicy.refusal("lan_peer_revoked", null).code shouldBe
                ShareTransferErrorCode.PEER_REVOKED
            ShareTransferErrorPolicy.refusal("lan_approval_ttl_invalid", null).code shouldBe
                ShareTransferErrorCode.APPROVAL_EXPIRED
            ShareTransferErrorPolicy.refusal("lan_pairing_expired", null).code shouldBe
                ShareTransferErrorCode.PAIRING_REQUIRED
            ShareTransferErrorPolicy.refusal("lan_item_body_incomplete", null) shouldBe ShareTransferError(
                code = ShareTransferErrorCode.PROTOCOL_FAILED,
                detail = "lan_item_body_incomplete",
                engineCode = "lan_item_body_incomplete",
            )
        }
    }
}
