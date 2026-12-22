# Elgani Full Root App Backup & Restore Integration

## Goal

Integrate the Android application backup/restore engine from the private
`Wallevve/Elgani-Cloud-Backup` project into TeleDrive, keeping TeleDrive as
the primary application and storage/transfer platform.

The target is a Titanium Backup / Swift Backup-style app-level backup workflow,
not a whole-device or boot-image backup tool.

## Integration boundary

- Keep TeleDrive's existing shared, UI, Telegram storage, encryption, transfer
  queue, and desktop modules intact.
- Add an Android-only root-backup feature under a dedicated package/module.
- Treat the backup engine as a producer/consumer of archive streams. It must
  not know whether the archive is stored locally, in Telegram, Google Drive,
  WebDAV, FTP, SMB, or SFTP.
- Reuse TeleDrive's transfer/storage abstraction for remote upload/download;
  root operations must remain on-device and require explicit user consent.
- Preserve upstream notices and comply with the source engine's GPL-3.0
  licensing obligations. The combined distributed application must be
  reviewed as a GPL-3.0-compliant derivative; do not silently retain an
  Apache-only distribution claim.

## Backup coverage

For each selected Android user/profile and package, inventory and record:

1. Base APK and every installed split APK (including ABI, density, language
   splits and install metadata).
2. Credential-encrypted app data (CE), normally under
   `/data/user/<userId>/<package>` (and legacy `/data/data` mapping).
3. Device-encrypted app data (DE), normally under
   `/data/user_de/<userId>/<package>`.
4. Shared external app data under `Android/data/<package>`.
5. OBB under `Android/obb/<package>`.
6. App media under `Android/media/<package>`.
7. Package metadata required to safely plan restore: package name, version
   code/name, target SDK, source APK paths, signing certificate digests,
   installed user, UID/appId, seInfo, storage UUID, split names, and backup
   feature flags.
8. Optional supported system state (runtime permissions/app-ops and other
   app-specific settings) only where Android version/OEM APIs permit reliable
   export and restoration.

Each category must be independently selectable, and the archive manifest must
record included, skipped, unavailable, and failed paths with explicit reasons.
A backup must never be marked complete if a selected mandatory source failed.

## Restore requirements

- Verify archive integrity, manifest version, checksums, package identity and
  signing-certificate compatibility before destructive work.
- Detect Android version, ABI, user/profile, storage and package-version
  incompatibilities and show them before restore.
- Install the base APK and split APKs as one package install session where
  needed; do not blindly overwrite a package signed by a different certificate.
- Stop/force-stop the target app before restoring its private data.
- Restore CE and DE into the system-created destination directories; preserve
  encryption policy and mount boundaries.
- Restore ownership, modes, capabilities where safely supported, and SELinux
  labels. Never follow symlinks outside the package destination or cross mount
  points during cleanup/extraction.
- Restore external data, OBB and media separately, respecting scoped-storage
  and adopted-storage differences.
- Reconcile runtime permissions/app-ops only through version-aware, supported
  mechanisms; never claim success for state Android refuses to restore.
- Verify restored files and package launch after restore.
- Provide pre-restore safety snapshot/rollback or a clearly enforced
  non-rollback warning. The upstream internal-data helper currently documents
  in-place restore without rollback; this must be addressed before enabling
  destructive restore in production.
- Keep an operation journal so interrupted backup/restore can be resumed or
  safely recovered.

## Hard limitations (must be surfaced honestly)

- Hardware-backed Android Keystore keys, DRM licenses, device-bound tokens,
  StrongBox material and some app secrets cannot generally be cloned to a
  different device. A copied database may still be unusable without those keys.
- Some apps deliberately exclude data from backup, use anti-tamper checks, or
  depend on server-side/device-bound state.
- Cross-device restore is best-effort and must not promise byte-for-byte
  equivalence for protected or hardware-bound state.
- System apps, shared-UID packages, work profiles, secondary users, adopted
  storage and OEM-specific paths need dedicated compatibility handling.
- This feature is app-data backup/restore, not a full partition, boot, modem,
  firmware, or ROM backup.

## Security

- Require an explicit root grant and show which package/path will be read or
  overwritten.
- Never run shell commands built from untrusted archive paths; validate package
  names and canonical destinations.
- Reject path traversal, absolute-path escape, unsafe symlink/hardlink entries,
  duplicate manifest paths and archive bombs.
- Verify checksums before extraction and authenticate encrypted archives.
- Keep root service IPC private to the app UID, validate every request, and
  expose progress/results without accepting arbitrary shell input from UI.
- Never upload an archive until the user has selected a destination and
  encryption policy.

## Implementation sequence

1. Port the root-service/AIDL boundary and required native libraries with
   package/namespace relocation and preserved license notices.
2. Port app inventory and APK/split-APK discovery.
3. Port backup source selection and archive creation for APK, CE, DE,
   external data, OBB and media.
4. Port restore preflight, APK install session, CE/DE/external restoration,
   metadata repair and verification.
5. Add archive manifest versioning, checksums, safe extraction, operation
   journal and rollback/safety snapshot.
6. Add TeleDrive storage adapter so app archives use the existing provider
   selection, encryption and resumable transfer queue.
7. Add Android UI: Apps, Backup, Restore, Backup History, per-category
   selection, compatibility warnings and progress.
8. Add unit/instrumentation tests and device test matrix before release.

## Current audit findings

- TeleDrive's Android app module is `:android`, with Java 21 and existing
  Compose/Koin/WorkManager/Room infrastructure.
- The Elgani source engine is in `source-next/app`; it contains a root-service
  AIDL interface, `RemoteRootService`, backup/restore services, APK install
  helpers, internal/external restore helpers, and native code.
- The source engine currently uses a separate Android app setup, package
  `com.xayah.databackup`, Java 11, hidden APIs, libsu and a native module.
  It cannot safely be copied as a few Kotlin files: its AIDL, native build,
  hiddenapi project, resources, dependency catalog and manifest/service
  declarations must be ported together.
- Upstream APK backup resolves `ApplicationInfo.sourceDir` plus
  `splitSourceDirs` for the requested package/user, then packages those paths
  through its native archive stream. The port keeps the safer intent of that
  flow but does not expose the upstream arbitrary-path archive API to the app.
- `BackupAppSourceHelper` explicitly models APK, CE, DE, Android/data,
  OBB and Android/media sources.
- `RestoreInternalDataHelper` performs in-place data replacement and
  metadata/SELinux repair, and explicitly has no rollback. Production
  integration must add a safety/rollback design before destructive restore.

## Implementation status on the feature branch

### Implemented on the feature branch

- Added typed backup categories, app identity, archive/container manifests, path
  validation, per-user data-root resolution and unit tests.
- Added installed-package inventory including base/split APK metadata and
  signing-certificate SHA-256 fingerprints.
- Added a narrow libsu RootService/AIDL bridge with root UID and Binder caller
  checks. It does not expose arbitrary shell commands or arbitrary filesystem
  paths to the UI.
- Implemented base/split APK streaming into a ZIP container with per-APK
  checksums and a whole-container digest.
- Implemented CE, DE, Android/data, OBB and media source planning and a
  privileged POSIX/PAX TAR writer. The archive records file hashes, mode,
  ownership, timestamps, SELinux context and symlink metadata; symlinks are
  recorded rather than followed.
- Added a preflight walk for each data category before writing its TAR entries.
  Unsupported special filesystem nodes now mark an optional category
  unavailable before it is written. If the tree changes during streaming, the
  complete backup aborts instead of silently keeping a partial category.
- Added an outer ZIP container with nested APK and data archives plus a typed
  manifest describing checksums, selected categories, entries and unavailable
  categories.
- Added restore metadata preflight checks for package identity, selected
  category coverage, unavailable categories, target user and declared nested
  containers.
- Added a read-only archive verifier for outer ZIP structure, nested container
  size and SHA-256, APK entry hashes, TAR path/type safety, data-file hashes,
  and symlink targets. It stages nested containers to bounded temporary files
  and rejects malformed or mismatched archives before restore work.
- Added a durable restore transaction journal and safety-snapshot manager.
  The manager creates a pre-restore archive through the root backup engine,
  fsyncs it, verifies the archive and package/user identity, stores a SHA-256
  digest, and atomically writes transaction state. Entering APPLYING rechecks
  snapshot integrity; interrupted APPLYING / ROLLBACK_REQUIRED records can be
  listed for recovery.
- Added unit tests for path safety, archive category coverage, unavailable
  categories, package mismatch, signer mismatch, archive checksum failures,
  snapshot lifecycle and refusal to apply after snapshot corruption.

### Not yet implemented / not production-ready

- Destructive restore is deliberately disabled. There is no APK install
  session, data extraction, CE/DE replacement, external-data restore,
  metadata/SELinux repair or actual rollback executor yet.
- The safety-snapshot manager and transaction journal are implemented as a
  standalone preparation/recovery-state component, but they are not yet wired
  into a destructive restore executor. A journal state of ROLLBACK_REQUIRED
  records the need for recovery; it does not itself restore files.
- Restore warning confirmation is not yet connected to UI.
- The feature is not connected to Android UI, persistent backup history or
  TeleDrive's upload/download transfer queue.
- Runtime permissions and app-ops export are not implemented.
- Special filesystem nodes (socket/FIFO/device) are not archived. Optional
  categories containing them are marked unavailable; if a filesystem race
  introduces one after preflight, the backup aborts.
- Rooted-device testing is still required for base-only and split APKs,
  CE/DE access, scoped-storage paths, large files, cancellation, SELinux
  metadata and filesystem race handling. A successful CI build alone does not
  prove correct behavior on a rooted device.

## Acceptance criteria

- A selected app backup contains every selected category and a complete,
  verifiable manifest.
- A missing/denied selected path is visible as skipped/failed; no false
  "success" state.
- Same-device restore of a test app restores its data and can relaunch.
- Cross-device restore reports signing, ABI, Android-version, profile and
  hardware-keystore limitations before execution.
- Interrupted transfers resume without corrupting the source archive.
- Corrupt or tampered archives are rejected before destructive restore.
- Tests cover symlink traversal, mount boundaries, UID changes, split APKs,
  missing CE/DE paths, SELinux repair failures and rollback/recovery.
