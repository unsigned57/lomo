//! Exercise the shared HTTP fixture over loopback, including the failure path.

#[cfg(test)]
mod tests {
    use anyhow::{Context, Result, ensure};
    use lomo_sync_fixture::{
        DAV_PASSWORD, DAV_USERNAME, HttpSyncFixture, S3_ACCESS_KEY_ID, S3_BUCKET, S3_REGION,
    };
    use std::collections::BTreeMap;
    use std::io::{Read, Write};
    use std::net::TcpStream;

    type Response = (u16, BTreeMap<String, String>, Vec<u8>);

    /// Sends one raw HTTP/1.1 request and parses `(status, headers, body)` — the fixture is
    /// an HTTP surface, so the pin must read the wire shape, not call internals.
    fn http(port: u16, request: &str) -> Result<Response> {
        let mut stream = TcpStream::connect(("127.0.0.1", port))?;
        stream.write_all(request.as_bytes())?;
        stream.set_read_timeout(Some(std::time::Duration::from_secs(5)))?;
        let mut raw = Vec::new();
        stream.read_to_end(&mut raw)?;
        let split = raw
            .windows(4)
            .position(|window| window == b"\r\n\r\n")
            .context("response header terminator")?;
        let (head_bytes, body_with_sep) = raw.split_at(split);
        let (_, body) = body_with_sep.split_at(4);
        let head = String::from_utf8_lossy(head_bytes);
        let mut lines = head.split("\r\n");
        let status_line = lines.next().context("status line")?;
        let status = status_line
            .split_whitespace()
            .nth(1)
            .context("status code")?
            .parse::<u16>()?;
        let mut headers = BTreeMap::new();
        for line in lines {
            let Some((name, value)) = line.split_once(':') else {
                continue;
            };
            headers.insert(name.trim().to_ascii_lowercase(), value.trim().to_owned());
        }
        Ok((status, headers, body.to_vec()))
    }

    fn dav_auth() -> String {
        format!(
            "Basic {}",
            data_encoding::BASE64.encode(format!("{DAV_USERNAME}:{DAV_PASSWORD}").as_bytes())
        )
    }

    fn s3_auth() -> String {
        format!(
            "AWS4-HMAC-SHA256 Credential={S3_ACCESS_KEY_ID}/20200101/{S3_REGION}/s3/aws4_request, \
             SignedHeaders=host;x-amz-date, Signature=deadbeef"
        )
    }

    #[test]
    fn webdav_put_get_and_preconditions() -> Result<()> {
        let fixture = HttpSyncFixture::start()?;
        let port = fixture.port();
        let auth = dav_auth();
        let put = |headers: &str| {
            http(
                port,
                &format!(
                    "PUT /dav/dir/a.txt HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n{headers}Content-Length: 3\r\n\r\nabc"
                ),
            )
        };
        let (status, _, _) = http(
            port,
            "PUT /dav/dir/a.txt HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc",
        )?;
        ensure!(status == 401, "unauthenticated PUT must be challenged");
        let (status, _, _) = http(
            port,
            &format!("MKCOL /dav/dir HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"),
        )?;
        ensure!(status == 201, "MKCOL creates the parent collection");
        let (status, headers, _) = put("")?;
        ensure!(status == 201, "first PUT creates the resource");
        let etag = headers.get("etag").context("ETag header")?;
        let (status, _, _) = put("If-None-Match: *\r\n")?;
        ensure!(
            status == 412,
            "If-None-Match:* on an existing resource fails"
        );
        let (status, _, _) = put(&format!("If-Match: {etag}\r\n"))?;
        ensure!(status == 200, "If-Match with the live ETag updates");
        let (status, _, body) = http(
            port,
            &format!("GET /dav/dir/a.txt HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"),
        )?;
        ensure!(status == 200);
        ensure!(body == b"abc", "GET returns the stored bytes");
        fixture.check_health()?;
        Ok(())
    }

    #[test]
    fn webdav_propfind_lists_collection() -> Result<()> {
        let fixture = HttpSyncFixture::start()?;
        let port = fixture.port();
        let auth = dav_auth();
        let etag = fixture.webdav_write("dir/seed.txt", b"seed");
        let (status, _, body) = http(
            port,
            &format!(
                "PROPFIND /dav/dir HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\nDepth: 1\r\n\r\n"
            ),
        )?;
        ensure!(status == 207, "PROPFIND answers multistatus");
        let xml = String::from_utf8_lossy(&body);
        ensure!(
            xml.contains("<d:href>/dav/dir/seed.txt</d:href>"),
            "multistatus lists the seeded file: {xml}"
        );
        ensure!(xml.contains("<d:getetag>"), "entries carry etags: {xml}");
        ensure!(
            xml.contains(etag.trim_matches('"')),
            "stored etag surfaces (xml-escaped): {xml}"
        );
        fixture.check_health()?;
        Ok(())
    }

    #[test]
    fn s3_object_lifecycle_and_listing() -> Result<()> {
        let fixture = HttpSyncFixture::start()?;
        let port = fixture.port();
        let auth = s3_auth();
        let (status, _, _) = http(
            port,
            &format!(
                "PUT /{S3_BUCKET}/ws/a HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\nContent-Length: 4\r\n\r\ndata"
            ),
        )?;
        ensure!(status == 200);
        let (status, headers, _) = http(
            port,
            &format!("HEAD /{S3_BUCKET}/ws/a HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"),
        )?;
        ensure!(status == 200);
        ensure!(headers.contains_key("etag"), "HEAD answers the etag");
        let (status, _, body) = http(
            port,
            &format!("GET /{S3_BUCKET}/ws/a HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"),
        )?;
        ensure!(status == 200);
        ensure!(body == b"data");
        let (status, _, body) = http(
            port,
            &format!(
                "GET /{S3_BUCKET}?list-type=2&prefix=ws%2F HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"
            ),
        )?;
        ensure!(status == 200);
        let xml = String::from_utf8_lossy(&body);
        ensure!(
            xml.contains("<Key>ws/a</Key>"),
            "listing shows the key: {xml}"
        );
        let (status, _, _) = http(
            port,
            &format!("PUT /{S3_BUCKET}/ws/b HTTP/1.1\r\nHost: x\r\nContent-Length: 1\r\n\r\nx"),
        )?;
        ensure!(status == 403, "missing SigV4 credential is rejected");
        fixture.check_health()?;
        Ok(())
    }

    #[test]
    fn s3_multipart_upload_lifecycle() -> Result<()> {
        let fixture = HttpSyncFixture::start()?;
        let port = fixture.port();
        let auth = s3_auth();
        let (status, _, body) = http(
            port,
            &format!(
                "POST /{S3_BUCKET}/ws/big?uploads HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"
            ),
        )?;
        ensure!(status == 200);
        let xml = String::from_utf8_lossy(&body);
        let upload_id = xml
            .split("<UploadId>")
            .nth(1)
            .and_then(|rest| rest.split("</UploadId>").next())
            .context("upload id")?
            .to_owned();
        for (part, bytes) in [(1, "hello"), (2, "world")] {
            let (status, _, _) = http(
                port,
                &format!(
                    "PUT /{S3_BUCKET}/ws/big?uploadId={upload_id}&partNumber={part} HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\nContent-Length: 5\r\n\r\n{bytes}"
                ),
            )?;
            ensure!(status == 200, "part {part} accepted");
        }
        let (status, _, _) = http(
            port,
            &format!(
                "POST /{S3_BUCKET}/ws/big?uploadId={upload_id} HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\nContent-Length: 0\r\n\r\n"
            ),
        )?;
        ensure!(status == 200, "complete assembles the object");
        let (_, _, body) = http(
            port,
            &format!(
                "GET /{S3_BUCKET}/ws/big HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"
            ),
        )?;
        ensure!(body == b"helloworld", "assembled bytes follow part order");
        fixture.check_health()?;
        Ok(())
    }

    #[test]
    fn fixture_stats_track_route_evidence() -> Result<()> {
        let fixture = HttpSyncFixture::start()?;
        let port = fixture.port();
        let before = fixture.stats().requests;
        let auth = dav_auth();
        let (options, _, _) = http(
            port,
            &format!("OPTIONS /dav/ HTTP/1.1\r\nHost: x\r\nAuthorization: {auth}\r\n\r\n"),
        )?;
        let (list, _, _) = http(
            port,
            &format!(
                "GET /{S3_BUCKET}?list-type=2 HTTP/1.1\r\nHost: x\r\nAuthorization: {}\r\n\r\n",
                s3_auth()
            ),
        )?;
        ensure!((options, list) == (200, 200));
        let stats = fixture.stats();
        ensure!(stats.requests >= before + 2, "requests counted");
        ensure!(
            stats
                .by_route
                .get("OPTIONS dav")
                .is_some_and(|count| *count > 0),
            "dav route evidence: {stats:?}"
        );
        ensure!(
            stats.by_route.get("GET s3").is_some_and(|count| *count > 0),
            "s3 route evidence: {stats:?}"
        );
        fixture.check_health()?;
        Ok(())
    }

    #[test]
    fn a_simulated_outage_is_observable_and_preserves_both_remote_bodies() -> Result<()> {
        let fixture = HttpSyncFixture::start()?;
        let dav = fixture.webdav_write("journal.md", b"first");
        let s3 = fixture.s3_write("journal.md", b"second");
        ensure!(!dav.is_empty() && !s3.is_empty());
        let get = format!(
            "GET /dav/journal.md HTTP/1.1\r\nHost: x\r\nAuthorization: {}\r\n\r\n",
            dav_auth()
        );
        fixture.set_available(false);
        let (outage, _, _) = http(fixture.port(), &get)?;
        ensure!(outage == 503);
        ensure!(fixture.stats().by_route.get("GET unavailable") == Some(&1));
        fixture.check_health()?;
        fixture.set_available(true);
        let (status, _, body) = http(fixture.port(), &get)?;
        ensure!(status == 200);
        ensure!(body == b"first");
        ensure!(
            fixture.webdav_files().get("journal.md").map(AsRef::as_ref)
                == Some(b"first".as_slice())
        );
        ensure!(
            fixture.s3_files().get("journal.md").map(AsRef::as_ref) == Some(b"second".as_slice())
        );
        fixture.check_health()?;
        Ok(())
    }

    #[test]
    fn an_incomplete_body_reports_transport_failure_instead_of_a_simulated_outage() -> Result<()> {
        let fixture = HttpSyncFixture::start()?;
        let mut stream = TcpStream::connect(("127.0.0.1", fixture.port()))?;
        stream.set_read_timeout(Some(std::time::Duration::from_secs(5)))?;
        stream.write_all(b"PUT /dav/a HTTP/1.1\r\nHost: x\r\nContent-Length: 8\r\n\r\npartial")?;
        stream.shutdown(std::net::Shutdown::Write)?;
        let mut reply = Vec::new();
        stream.read_to_end(&mut reply)?;
        ensure!(reply.is_empty());
        ensure!(fixture.check_health().is_err());
        ensure!(fixture.webdav_files().is_empty());
        Ok(())
    }
}
