# Security Policy

## Reporting a vulnerability

Please **do not** open a public GitHub issue for an unpatched security or privacy vulnerability.

Instead, report it privately via [GitHub Security Advisories](https://github.com/gabrieltpiber/Clicada/security/advisories/new) on this repository. Include:

- A clear description of the issue and which boundary it affects.
- Steps to reproduce or a minimal proof-of-concept (for example, a malformed DNG sample or reproduction test).
- The commit SHA or app version, plus device model and Android version if applicable.

We will acknowledge receipt and coordinate a fix before public disclosure.

## Security and privacy boundaries in scope

clicada. runs completely offline and treats imported files as untrusted input. Reports affecting any of the following boundaries are in scope:

- **Hostile DNG parsing and demosaicing (`engine/src/dng.rs`, `engine/src/demosaic.rs`):** out-of-bounds reads, integer overflows, excessive memory allocation / OOM crashes, or panics triggered by crafted DNG files.
- **JNI and GPU bridge (`engine/android/`):** memory safety bugs in `unsafe` JNI/Vulkan/GLES code, uncaught Rust panics crossing the JNI boundary, or malformed buffer handling.
- **Offline and private-by-construction guarantees:** anything that introduces network access, leaks private DNG originals from app-private `no_backup/` storage, or breaks Android backup / device-transfer opt-out (`allowBackup="false"`, `data_extraction_rules.xml`, enforced by `ManifestPrivacyTest`).
- **Import / export URI handling:** path traversal, unintended file disclosure, or corruption when reading user-selected DNGs or exporting JPEGs/DNGs.

## Out of scope

- Attacks requiring root access, physical unlocked device access, or another privileged process running as the same Android UID.
- Syncing or sharing of files that the user explicitly exported to Gallery or external storage via **Save JPEG** or **Export DNG**.
