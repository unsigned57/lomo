# Fixtures & Characterization Goldens

Markdown corpus files are byte-sensitive test inputs — never reformat them.

| Directory | Purpose |
| --- | --- |
| `contracts/` | Capability contracts (`workspace`, `store`, `sync`, `lan`, `shell`), checked by `lomo-architecture-tests` |
| [android/](android/) | Two PNGs and a video for the [Android picker and playback scenarios](../specs/memo/attachments.feature). [Nearby sharing](../specs/lan/nearby_devices.feature) also checks both Markdown references and compares the received photos' SHA-256 digests with the originals. |
| `archive/` | Legacy v2 ZIP fixture for restore tests |
| `baselines/` | Sync safety (`sync-safe-behavior.v1.json`), performance (`performance.v1.json`) and [legacy test ceilings](baselines/legacy-test-ratchet.v1.json). Follow the [test retirement procedure](../quality/testing.md#replacing-legacy-tests) when lowering the ceilings. |
| `markdown/` | Source-format Markdown corpus |
| `remote/` | Provider layout and rclone crypt interoperability vectors |
| `characterization/markdown/` | Stored memo goldens (`schema_version = 1`), consumed by `crates/lomo-workspace/tests/document_model_contract.rs` |
| `characterization/semantic-ui/` | `RenderDocumentV1` semantic goldens (`schema_version = 1`), consumed by `crates/lomo-workspace/tests/render_document_contract.rs` |

## Golden rules & update procedure

- **Scope**: goldens lock external/open-format behavior only (content text, tags, attachment paths, stable memo ids, source line spans, byte length, render projections). Compose styling, storage internals, and timezone-dependent absolute epoch millis are never golden authority.
- **Fail closed**: missing/malformed goldens fail closed; test runs never overwrite expected data.
- **Updating**: for an intentional external-contract change, verify the semantic delta against an independent oracle, update only affected expectations, record rationale below if non-obvious, and validate with:
  ```bash
  cargo test -p lomo-workspace --test document_model_contract --test render_document_contract --locked
  ```
- Never freeze a suspected parser/projection bug as a golden; investigate the owner instead.

## Active semantic decisions

- `markdown/*` UTF-8 parse & double-parse stability: open Markdown bytes, memo id/content/tags/attachments/spans stay deterministic across re-parses; unedited write-back preserves BOM and CRLF/LF bytes.
- `markdown/invalid-utf8.bin`: fails closed with a typed error (never empty success).
- `markdown/empty.md`: yields zero memos (no synthetic body).
- `markdown/dst-edge.md`: locks logical time headers + ids, not host-timezone epoch millis.
- `remote/*` & rclone crypt vectors (`status=verified`): path layout and standard filename/directory encryption interoperability only; no live network.
- `semantic-ui/*`: Rust `RenderDocumentV1` preserves `:` in plain text, projects `[[target]]` as typed `WikiReference` (plain text = `target`), joins list item inlines and projects `SoftBreak` as `\n`.
