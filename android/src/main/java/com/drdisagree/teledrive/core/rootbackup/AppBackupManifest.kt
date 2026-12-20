package com.drdisagree.teledrive.core.rootbackup

/**
 * Stable metadata contract for an app backup archive.
 *
 * The manifest intentionally records partial/skipped results instead of
 * allowing an incomplete backup to be reported as successful.
 */
data class AppBackupManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val targetSdk: Int,
    val sourceUserId: Int,
    val sourceUid: Int,
    val signingCertificateSha256: List<String>,
    val selectedCategories: Set<BackupCategory>,
    val entries: List<BackupManifestEntry>
) {
    init {
        require(schemaVersion == CURRENT_SCHEMA_VERSION) { "Unsupported manifest schema: $schemaVersion" }
        require(packageName.isNotBlank()) { "Package name is required." }
        require(sourceUserId >= 0) { "User ID must not be negative." }
        require(sourceUid >= 0) { "UID must not be negative." }
        require(selectedCategories.isNotEmpty()) { "Selected categories cannot be empty." }
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

data class BackupManifestEntry(
    val category: BackupCategory,
    /** Relative archive path only; absolute device paths must never be serialized here. */
    val archivePath: String?,
    val status: EntryStatus,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    val reason: String? = null
) {
    init {
        require(sizeBytes == null || sizeBytes >= 0) { "Entry size cannot be negative." }
        require(archivePath == null || (!archivePath.startsWith('/') && !archivePath.startsWith("\\"))) {
            "Archive paths must be relative."
        }
        require(archivePath == null || '\\' !in archivePath) {
            "Backslash separators are not allowed in archive paths."
        }
        require(archivePath == null || archivePath.split('/').all { it.isNotEmpty() && it != "." && it != ".." }) {
            "Archive path traversal or empty path segments are not allowed."
        }
        require(status == EntryStatus.INCLUDED || reason != null) {
            "Skipped, unavailable, and failed entries must include a reason."
        }
    }
}

enum class EntryStatus {
    INCLUDED,
    SKIPPED,
    UNAVAILABLE,
    FAILED
}
