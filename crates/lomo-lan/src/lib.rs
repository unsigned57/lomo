//! LAN device-to-device transfer core (`lomo-lan`) — stage 6 owner.
//!
//! Sole owner of LAN device trust and transfer: peer identity, pairing transcript and short
//! authentication code, revocation, the versioned TCP control/chunk wire, session key derivation,
//! bounded approval previews, resumable chunked transfer, and per-item authorization of
//! received memos for the host `WorkspaceSession` writer.
//!
//! Deliberately does **not** depend on `lomo-sync`: LAN peer trust belongs to the device
//! installation, never to a workspace baseline, tombstone or remote conflict session.
//!
//! Kotlin keeps NSD, Android network topology/permission, multicast lock, Keystore private-key
//! operations and Compose. This crate never opens a `content://` URI, decodes media, or writes user
//! files itself — received items commit through `lomo-application` session writes at the native edge.

#![deny(unsafe_code)]

mod batch;
mod commit;
mod error;
mod frame;
mod identity;
mod journal;
mod limits;
mod mirror;
mod pairing;
mod pool;
mod runtime;
mod session;
mod transport;

pub use batch::{
    LanApproval, LanAttachmentRef, LanBatchDecision, LanBatchId, LanBatchPlan, LanBatchPreview,
    LanBatchSnapshot, LanDurableBatch, LanItemId, LanItemOutcome, LanItemPlan,
};
pub use commit::{
    ApprovedGeneration, AuthorizedReceivedAttachment, AuthorizedReceivedCreate, ReceivedItem,
    authorize_item_commit,
};
pub use error::{
    authentication as lan_authentication, cancelled as lan_cancelled, conflict as lan_conflict,
    corrupt_state as lan_corrupt_state, network as lan_network, permission as lan_permission,
    resource_limit as lan_resource_limit, storage as lan_storage, validation as lan_validation,
};
pub use frame::{
    FrameKind, LAN_FRAME_HEADER_BYTES, LAN_FRAME_MAGIC, LAN_PROTOCOL_VERSION, LanFrame,
    decode_frame, encode_frame, peek_declared_payload_len,
};
pub use identity::{
    DEVICE_PUBLIC_KEY_BYTES, DeviceId, DevicePublicKey, DeviceSigner, DisplayName, PeerRecord,
};
pub use journal::{
    LAN_RECORD_MAGIC, LanJournal, LanJournalPaths, LanStagedPayload, decode_record, encode_record,
};
pub use limits::{
    AEAD_TAG_BYTES, APPROVAL_TTL_MS, CHUNK_PLAINTEXT_BYTES, LAN_BATCH_RETIRE_DELAY_MS,
    LAN_DURABLE_SCHEMA, LAN_SESSION_WITNESS_RETENTION_MS, MAX_ATTACHMENT_BYTES, MAX_BATCH_ITEMS,
    MAX_BATCH_TOTAL_BYTES, MAX_CONTROL_PAYLOAD_BYTES, MAX_DISPLAY_NAME_BYTES,
    MAX_INBOUND_CONNECTIONS, MAX_INFLIGHT_CHUNKS, MAX_LAN_RECORD_BYTES, MAX_OUTBOUND_CHANNELS,
    MAX_PAIR_HELLO_SOURCES, MAX_PAIR_HELLOS_PER_WINDOW, MAX_PENDING_PAIRINGS, MAX_PENDING_SESSIONS,
    MAX_PREVIEW_TITLE_CHARS, MAX_SEALED_CHUNK_PAYLOAD_BYTES, MAX_SNAPSHOT_ENTRIES,
    MAX_TRUSTED_PEERS, PAIR_HELLO_WINDOW_MS, PAIRING_CODE_DIGITS, PAIRING_TTL_MS,
    RUNTIME_CHUNK_PLAINTEXT_BYTES, RUNTIME_CHUNK_PLAINTEXT_BYTES_U32, SESSION_TTL_MS,
    remaining_ttl_ms,
};

pub use mirror::{
    MirrorAdmission, MirrorFile, MirrorFileStage, MirrorPartition, MirrorPartitionDigest,
    MirrorSource, MirrorTarget, WorkspaceMirrorSession,
};

pub use pairing::{
    PairingRole, PairingTranscript, derive_pairing_code, verify_pairing_confirmation,
};
pub use pool::LanConnectionPool;
pub use runtime::{
    ChunkSendPlan, DiscoveredPeerEndpoint, LanBatchExchange, LanBatchRecovery, LanBindCandidate,
    LanCommittableItem, LanControlSend, LanDiscoverySnapshot, LanNetworkSnapshot, LanOutgoingBatch,
    LanOutgoingBatchDrive, LanPairingChallenge, LanPairingExchange, LanPairingId, LanPendingBatch,
    LanReceivedBatchDecision, LanReceivedBatchDrive, LanReceivedItemOutcome,
    LanReceivedItemRecovery, LanRuntimeInbox, LanServiceManager, LanServicePhase,
    LanServiceSnapshot, LanSessionChallenge, LanSessionExchange, LanSessionPhase,
    LanSessionSnapshot,
};
pub use session::{
    ATTACHMENT_SLOT_BODY, ChunkBinding, ControlBinding, LanDirection, LanSessionId,
    SessionControlKind, SessionKey, SessionTranscript,
};

pub use transport::{FrameStream, LanDeadlines, accept_peer, bind_listener, connect_peer};
