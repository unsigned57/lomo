use lomo_sync::{ContentDigest, RemoteSyncPort, SyncPath, VerifyExpectation, VerifyStatus};

/// Both protocols expose the same outcomes, including when metadata is the only available evidence.
pub fn verify_objects(
    remote: &dyn RemoteSyncPort,
    actual: &ContentDigest,
    wrong: &ContentDigest,
    token: &str,
    deny_downloads: impl FnOnce(),
) -> Result<(), Box<dyn std::error::Error>> {
    let present = SyncPath::parse("memo/v.md")?;
    let missing = SyncPath::parse("memo/missing.md")?;
    let expected =
        |path: &SyncPath, digest: Option<&ContentDigest>, token: Option<&str>| VerifyExpectation {
            path: path.clone(),
            expected_digest: digest.cloned(),
            expected_token: token.map(str::to_owned),
        };
    let verified = VerifyStatus::Verified {
        path: present.clone(),
        digest: actual.clone(),
        remote_token: token.to_owned(),
    };
    let failed = |path: &SyncPath, code: &str| VerifyStatus::Failed {
        path: path.clone(),
        code: code.to_owned(),
    };

    let results = remote.verify(&[
        expected(&present, Some(actual), None),
        expected(&missing, None, None),
        expected(&present, None, None),
        expected(&missing, Some(actual), Some(token)),
        expected(&present, Some(wrong), None),
        expected(&present, Some(actual), Some("old-version")),
    ])?;
    let statuses = [
        verified.clone(),
        VerifyStatus::AbsentVerified {
            path: missing.clone(),
        },
        failed(&present, "verify_expected_absent_present"),
        failed(&missing, "verify_expected_present_missing"),
        failed(&present, "verify_digest_mismatch"),
        verified.clone(),
    ];
    if results.results != statuses {
        return Err(format!("expected {statuses:?}, got {:?}", results.results).into());
    }

    deny_downloads();
    let evidence = remote.verify(&[expected(&present, Some(actual), Some(token))])?;
    if evidence.results != [verified] {
        return Err(format!("matching strong token was not accepted: {evidence:?}").into());
    }
    if remote
        .verify(&[expected(&present, Some(actual), Some("old-version"))])?
        .all_verified()
    {
        return Err("a stale token cannot certify an unreadable object".into());
    }
    Ok(())
}
