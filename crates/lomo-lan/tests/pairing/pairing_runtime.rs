#![deny(unsafe_code)]

#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "contract tests use fail-fast cryptographic and filesystem fixtures"
)]
mod tests {
    use std::thread;

    use aws_lc_rs::encoding::AsBigEndian;
    use aws_lc_rs::rand::SystemRandom;
    use aws_lc_rs::signature::{ECDSA_P256_SHA256_ASN1_SIGNING, EcdsaKeyPair, KeyPair};
    use lomo_lan::{
        DevicePublicKey, DiscoveredPeerEndpoint, DisplayName, LAN_PROTOCOL_VERSION,
        LanBindCandidate, LanNetworkSnapshot, LanServiceManager,
    };

    struct TestIdentity {
        key: EcdsaKeyPair,
        public: DevicePublicKey,
        rng: SystemRandom,
    }

    impl TestIdentity {
        fn generate() -> Self {
            let key = EcdsaKeyPair::generate(&ECDSA_P256_SHA256_ASN1_SIGNING)
                .expect("P-256 identity generates");
            let encoded: aws_lc_rs::encoding::EcPublicKeyUncompressedBin<'_> =
                key.public_key().as_be_bytes().expect("public key exports");
            let public = DevicePublicKey::parse(encoded.as_ref()).expect("public key parses");
            Self {
                key,
                public,
                rng: SystemRandom::new(),
            }
        }

        fn sign(&self, transcript: &[u8]) -> Vec<u8> {
            self.key
                .sign(&self.rng, transcript)
                .expect("device key signs")
                .as_ref()
                .to_vec()
        }
    }

    fn configure(
        manager: &mut LanServiceManager,
        identity: &TestIdentity,
        name: &str,
    ) -> Result<(), lomo_core::LomoError> {
        manager.configure_identity(identity.public.clone(), DisplayName::parse(name)?)
    }

    fn manager(identity: &TestIdentity, name: &str) -> (tempfile::TempDir, LanServiceManager) {
        let root = tempfile::tempdir().expect("app-private root exists");
        let mut manager = LanServiceManager::open(root.path()).expect("runtime opens");
        configure(&mut manager, identity, name).expect("identity configures");
        manager
            .update_network(
                LanNetworkSnapshot::new(
                    1,
                    true,
                    vec![LanBindCandidate::parse("127.0.0.1", 0).expect("loopback candidate")],
                )
                .expect("network snapshot"),
            )
            .expect("network publishes");
        manager.start().expect("listener starts");
        (root, manager)
    }

    fn endpoint(
        manager: &LanServiceManager,
        identity: &TestIdentity,
        name: &str,
    ) -> DiscoveredPeerEndpoint {
        let address = manager
            .snapshot()
            .listen_address()
            .expect("listener address")
            .parse::<std::net::SocketAddr>()
            .expect("socket address");
        DiscoveredPeerEndpoint::parse(
            lomo_lan::DeviceId::derive(&identity.public).as_str(),
            name,
            &address.ip().to_string(),
            address.port(),
            LAN_PROTOCOL_VERSION,
        )
        .expect("discovered endpoint")
    }

    fn handle_one_inbound(manager: &mut LanServiceManager, now_ms: i64) {
        let listener = manager
            .clone_listener()
            .expect("listener clones")
            .expect("listener is bound");
        let mut accepted = None;
        for _ in 0..50 {
            if let Some(conn) =
                LanServiceManager::accept_one(&listener).expect("inbound accept polls")
            {
                accepted = Some(conn);
                break;
            }
        }
        let (stream, peer_address) =
            accepted.expect("expected inbound LAN control connection within poll budget");
        manager
            .handle_inbound(stream, peer_address, now_ms)
            .expect("inbound control frame handles");
    }

    #[test]
    fn both_users_must_confirm_the_same_rust_owned_transcript_before_trust_is_stored() {
        let phone = TestIdentity::generate();
        let tablet = TestIdentity::generate();
        let (_phone_root, mut phone_runtime) = manager(&phone, "Phone");
        let (_tablet_root, tablet_runtime) = manager(&tablet, "Tablet");
        let tablet_endpoint = endpoint(&tablet_runtime, &tablet, "Tablet");

        configure(&mut phone_runtime, &phone, "Studio").expect("rename before pairing");
        assert!(matches!(
            configure(&mut phone_runtime, &tablet, "Studio"),
            Err(error) if error.code() == "lan_device_identity_changed"
        ));
        let responder = thread::spawn(move || {
            let mut runtime = tablet_runtime;
            handle_one_inbound(&mut runtime, 1_700_000_000_000);
            runtime
        });
        let phone_challenge = phone_runtime
            .begin_pairing(&tablet_endpoint, 1_700_000_000_000, 300_000)
            .expect("initiator exchanges hello/accept");
        let tablet_runtime = responder.join().expect("responder returns");
        let tablet_challenge = tablet_runtime
            .pairing_challenge(phone_challenge.pairing_id())
            .expect("responder exposes the pending challenge");

        assert_eq!(tablet_challenge.peer_display_name().as_str(), "Studio");
        // The name visible when this exchange began must survive a later local rename.
        configure(&mut phone_runtime, &phone, "Desk").expect("rename during pairing");
        assert_eq!(phone_challenge.short_code(), tablet_challenge.short_code());
        assert_eq!(
            phone_challenge.transcript_to_sign(),
            tablet_challenge.transcript_to_sign(),
            "both Keystore adapters must sign the same Rust-owned bytes"
        );

        let phone_signature = phone.sign(phone_challenge.transcript_to_sign());
        let phone_confirm_id = phone_challenge.pairing_id().clone();
        let tablet_receiver = thread::spawn(move || {
            let mut runtime = tablet_runtime;
            handle_one_inbound(&mut runtime, 1_700_000_010_000);
            runtime
        });
        phone_runtime
            .confirm_pairing(&phone_confirm_id, &phone_signature, 1_700_000_010_000)
            .expect("phone confirms locally and sends its signature");
        let mut tablet_runtime = tablet_receiver.join().expect("tablet returns");

        assert!(
            phone_runtime
                .inbox(1_700_000_010_001)
                .expect("phone reads its outstanding requests")
                .pairing_challenges()
                .is_empty(),
            "the phone user already checked the code"
        );
        assert_eq!(
            tablet_runtime
                .inbox(1_700_000_010_001)
                .expect("tablet still has to confirm")
                .pairing_challenges(),
            std::slice::from_ref(&tablet_challenge)
        );
        assert_eq!(phone_runtime.peers().len(), 0);
        assert_eq!(
            tablet_runtime.peers().len(),
            0,
            "one confirmation never stores trust"
        );

        let tablet_signature = tablet.sign(tablet_challenge.transcript_to_sign());
        let tablet_confirm_id = tablet_challenge.pairing_id().clone();
        let phone_receiver = thread::spawn(move || {
            let mut runtime = phone_runtime;
            handle_one_inbound(&mut runtime, 1_700_000_020_000);
            runtime
        });
        tablet_runtime
            .confirm_pairing(&tablet_confirm_id, &tablet_signature, 1_700_000_020_000)
            .expect("tablet confirms locally and sends its signature");
        let phone_runtime = phone_receiver.join().expect("phone returns");

        assert_eq!(phone_runtime.peers().len(), 1);
        assert_eq!(tablet_runtime.peers().len(), 1);
        assert!(
            phone_runtime
                .peers()
                .contains_key(&lomo_lan::DeviceId::derive(&tablet.public))
        );
        assert!(
            tablet_runtime
                .peers()
                .get(&lomo_lan::DeviceId::derive(&phone.public))
                .is_some_and(|peer| peer.display_name().as_str() == "Studio")
        );
    }

    #[test]
    fn pairing_confirmation_after_the_deadline_stores_no_peer() {
        let phone = TestIdentity::generate();
        let tablet = TestIdentity::generate();
        let (_phone_root, mut phone_runtime) = manager(&phone, "Phone");
        let (_tablet_root, tablet_runtime) = manager(&tablet, "Tablet");
        let tablet_endpoint = endpoint(&tablet_runtime, &tablet, "Tablet");
        let responder = thread::spawn(move || {
            let mut runtime = tablet_runtime;
            handle_one_inbound(&mut runtime, 1_000);
            runtime
        });
        let challenge = phone_runtime
            .begin_pairing(&tablet_endpoint, 1_000, 50)
            .expect("pairing starts");
        assert_eq!(
            challenge.remaining_ttl_ms(1_000),
            50,
            "Kotlin may only display remaining time from the protocol deadline"
        );
        assert_eq!(
            challenge.remaining_ttl_ms(1_051),
            0,
            "remaining time is zero after the protocol deadline"
        );
        let tablet_runtime = responder.join().expect("responder returns");

        let error = phone_runtime
            .confirm_pairing(
                challenge.pairing_id(),
                &phone.sign(challenge.transcript_to_sign()),
                1_051,
            )
            .expect_err("expired pairing must fail closed");
        assert_eq!(error.code(), "lan_pairing_expired");
        assert!(phone_runtime.peers().is_empty());
        assert!(tablet_runtime.peers().is_empty());
    }

    #[test]
    fn declining_the_short_code_discards_local_pairing_without_storing_trust() {
        let phone = TestIdentity::generate();
        let tablet = TestIdentity::generate();
        let (_phone_root, mut phone_runtime) = manager(&phone, "Phone");
        let (_tablet_root, tablet_runtime) = manager(&tablet, "Tablet");
        let tablet_endpoint = endpoint(&tablet_runtime, &tablet, "Tablet");
        let responder = thread::spawn(move || {
            let mut runtime = tablet_runtime;
            handle_one_inbound(&mut runtime, 1_000);
            runtime
        });
        let challenge = phone_runtime
            .begin_pairing(&tablet_endpoint, 1_000, 60_000)
            .expect("pairing starts");
        let tablet_runtime = responder.join().expect("responder returns");

        phone_runtime
            .decline_pairing(challenge.pairing_id())
            .expect("pending pairing declines");

        assert!(
            phone_runtime
                .pairing_challenge(challenge.pairing_id())
                .is_none()
        );
        assert!(phone_runtime.peers().is_empty());
        assert!(tablet_runtime.peers().is_empty());
    }
}
