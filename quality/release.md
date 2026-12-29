# Release Contract

Documentation examples never authorize publishing or pushing tags.

## Android release

- **Signing**: `apps/android/app/module.yaml` (`settings.android.signing`) reads `apps/android/app/keystore.properties` (`storeFile` relative to `apps/android/app/`, `storePassword`, `keyAlias`, `keyPassword`). Missing/incomplete config fails closed (no debug fallback).
- **Build (`just build android release [arm64|armv7|x86|x86_64|all]`, default `arm64`)**: `lomo-xtask` validates baseline profiles (`profgen`) + keystore, builds `lomo-native` (`release-android`, `-Z build-std`), regenerates BoltFFI `native-bindings` and `liblomo_native_jni.so`, builds & signs APKs, verifies ABI ELFs / JNI compression / absence of unselected ABIs or legacy libs / `assets/dexopt/baseline.prof`, and runs `apksigner verify`. Outputs under `target/lomo/artifacts/android/release/`: universal `lomo-v<ver>-vc<versionCode>.apk` and split `Lomo-<ver>-<abi>.apk`.
- **Tag workflow (`v*`, `.github/workflows/android_release.yml`)**: requires `docs/releases/<tag>.md` and green `architecture_checks.yml` (`check`, `rust-host`, `android-kotlin`, `native`, `quality`) on the exact commit (blocks on missing/failed/cancelled runs; never re-runs checks). Four runners build per-ABI native artifacts; xtask validates digests/profiles and builds/signs APKs. Never duplicate native/signing/validation logic outside xtask.
- **In-place upgrade**: keep package ID `com.lomo.app` and original release cert; on-device upgrade checks compare `apksigner verify --print-certs`, test `adb install -r`, and verify version/launch/data preservation.

### Release resource checklist

`just ci` runs `quality/scripts/check_string_resource_parity.sh` (`values` vs `values-zh-rCN`; do not add empty resource dirs). Before release, verify:
- `file_paths.xml` exposes only share images and validated update APKs with cleanup;
- merged manifest `allowBackup`/`fullBackupContent`/`dataExtractionRules` matches credential/sync/workspace policy;
- localized copy parity for permission, sync, recovery, update, and destructive prompts;
- every permission has purpose, denial fallback, and settings recovery;
- widget previews (sizes, strings, actions) and API 33 shader gate / reduced-animation fallback.

## TUI release

Tag `tui-v<semver>` triggers `.github/workflows/tui_release.yml` (host checks + per-OS `lomo-platform-fs` verification, packages `lomo` + `LICENSE` + shell completions + `.sha256`). Unsigned macOS binaries need `xattr -d com.apple.quarantine lomo`. Arch recipes live under `apps/tui/packaging/arch/` (`lomo-bin/PKGBUILD` updates `pkgver` + `updpkgsums` post-release; `lomo-local/PKGBUILD` packages local release binary).

## Release notes format (`docs/releases/v<ver>.md`)

Bilingual (English + Chinese), user-facing outcomes only — **never expose internal class names, packages, schemas, or dependency inventories**. Omit empty categories.

- Heading: `## Lomo v<semver>`
- Summary: one English paragraph followed by one Chinese paragraph (no bullets).
- Category headings (as needed):
  - `### ✨ New Features and Improvements / 新功能与改进`
  - `### 🐞 Bug Fixes / 缺陷修复`
- Bullet format (past-tense active English verb; natural, non-literal Chinese; keep public terms like `Markdown`/`S3`/`Android`/`API`/`SAF` in English):

```markdown
- **English Title / 中文标题**
  Implemented user-visible improvement without internal class names.
  以自然中文概述该用户可见改进。
```
