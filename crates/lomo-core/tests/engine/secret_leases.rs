#[cfg(test)]
mod tests {
    use std::time::Duration;

    use crate::failure_support::ResultFailureTestExt;
    use crate::support::ResultTestExt;
    use lomo_core::{EphemeralSecretVault, SecretLeaseId, SecretMaterial};

    #[test]
    fn only_a_live_lease_returns_the_original_material() {
        let vault = EphemeralSecretVault::new();
        let unknown = SecretLeaseId::parse("lease-never-issued").must_succeed("unknown lease");
        assert_eq!(
            vault.resolve(&unknown).must_fail("unknown").code(),
            "secret_lease_missing"
        );
        let secret = b"fixture-credential";
        let lease = vault
            .put(
                SecretMaterial::from_bytes(secret.to_vec()),
                Duration::from_mins(1),
            )
            .must_succeed("issue");
        assert!(!lease.as_str().contains("fixture-credential"));
        assert_eq!(
            vault.resolve(&lease).must_succeed("resolve").as_bytes(),
            secret
        );
        vault.revoke(&lease);
        assert_eq!(
            vault.resolve(&lease).must_fail("revoked").code(),
            "secret_lease_missing"
        );
        let expired = vault
            .put(SecretMaterial::from_bytes(secret.to_vec()), Duration::ZERO)
            .must_succeed("issue expired");
        assert_eq!(
            vault.resolve(&expired).must_fail("expired").code(),
            "secret_lease_expired"
        );
    }
}
