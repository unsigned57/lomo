use std::{path::Path, time::Duration};

use lomo_core::LomoError;
use lomo_sync::{MapRemoteObjectSource, S3Adapter, S3AddressingStyle, S3Credentials, S3Endpoint};

pub fn connect(
    url: &str,
    dir: &Path,
    objects: MapRemoteObjectSource,
) -> Result<S3Adapter<MapRemoteObjectSource>, LomoError> {
    let endpoint = S3Endpoint::parse(
        url,
        "bucket",
        "lomo/",
        "us-east-1",
        S3AddressingStyle::PathStyle,
    )?;
    let credentials = S3Credentials::new("test-access", "test-secret")?;
    S3Adapter::connect(endpoint, credentials, dir, objects, Duration::from_secs(5))
}
