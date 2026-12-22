package com.drdisagree.teledrive.feature.rootbackup

import kotlinx.serialization.Serializable

/**
 * Stable, app-independent contract for root-backed application archives.
 *
 * This layer deliberately does not execute shell commands or perform privileged I/O.
 * The root-service adapter is responsible for discovering real source paths and streaming
 * validated entries into TeleDrive's storage/transfer pipeline.
 */
@Serializable
enum class RootBackupCategory {
    APK,
    CREDENTIAL_ENCRYPTED_DATA,
    DEVICE_ENCRYPTED_DATA,
    EXTERNAL_DATA,
    OBB,
    MEDIA,
    RUNTIME_STATE,
}

@Serializable
data class RootBackupSelection(
    val categories: Set<RootBackupCategory>,
) {
    init {
        require(categories.isNotEmpty()) { "At least one backup category must be selected." }
    }
}

@Serializable
data class RootBackupAppIdentity(
    val packageName: String,
    val userId: Int,
    val uid: Int,
    val versionCode: Long,
    val versionName: String? = null,
    /** SHA-256 digest of the installed signing certificate, lowercase or uppercase hex. */
    val signingCertificateSha256: String,
) {
    init {
        require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
        require(userId >= 0) { "Android user ID cannot be negative." }
        require(uid >= 0) { "Linux UID cannot be negative." }
        require(versionCode >= 0) { "Version code cannot be negative." }
        require(SHA256.matches(signingCertificateSha256)) {
            "Signing certificate digest must be a 32-byte SHA-256 hex string."
        }
    }

    private companion object {
        val PACKAGE_NAME = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
        val SHA256 = Regex("^[A-Fa-f0-9]{64}$")
    }
}

@Serializable
data class RootBackupApkArtifact(
    /** Null for the base APK; otherwise the package split name. */
    val splitName: String?,
    /** Path inside the archive, never a device filesystem path. */
    val archivePath: String,
    val sha256: String,
    /** Nested archive path containing this APK artifact, if applicable. */
    val containerPath: String? = null,
) {
    init {
        require(ArchivePathSafety.isSafeRelativePath(archivePath)) {
            "APK archive path must be a safe relative path."
        }
        require(Regex("^[A-Fa-f0-9]{64}$").matches(sha256)) {
            "APK checksum must be a SHA-256 hex string."
        }
        require(containerPath == null || ArchivePathSafety.isSafeRelativePath(containerPath)) {
            "Unsafe nested archive path."
        }
    }
}

@Serializable
data class RootBackupEntry(
    val category: RootBackupCategory,
    /** Path relative to the category root, not an absolute device path. */
    val relativePath: String,
    val archivePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val mode: Int? = null,
    val ownerUid: Int? = null,
    val selinuxContext: String? = null,
    val ownerGid: Int? = null,
    val modifiedTimeEpochMillis: Long? = null,
    val fileType: String? = null,
    val linkTarget: String? = null,
    /** Name of the nested archive containing this entry, when the backup is a container. */
    val containerPath: String? = null,
) {
    init {
        require(ArchivePathSafety.isSafeRelativePath(relativePath)) {
            "Entry source path must be relative and traversal-free."
        }
        require(ArchivePathSafety.isSafeRelativePath(archivePath)) {
            "Entry archive path must be relative and traversal-free."
        }
        require(sizeBytes >= 0) { "Entry size cannot be negative." }
        require(Regex("^[A-Fa-f0-9]{64}$").matches(sha256)) {
            "Entry checksum must be a SHA-256 hex string."
        }
        require(ownerUid == null || ownerUid >= 0) { "Owner UID cannot be negative." }
        require(ownerGid == null || ownerGid >= 0) { "Owner GID cannot be negative." }
        require(modifiedTimeEpochMillis == null || modifiedTimeEpochMillis >= 0) { "Modification time cannot be negative." }
        require(fileType == null || fileType in setOf("file", "directory", "symlink")) { "Unsupported archive entry type." }
        require(linkTarget == null || fileType == "symlink") { "Only symlink entries can have a link target." }
        require(containerPath == null || ArchivePathSafety.isSafeRelativePath(containerPath)) { "Unsafe nested archive path." }
    }
}

@Serializable
data class RootBackupContainerArtifact(
    val archivePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val contentType: String,
) {
    init {
        require(ArchivePathSafety.isSafeRelativePath(archivePath)) { "Unsafe container archive path." }
        require(sizeBytes >= 0) { "Container size cannot be negative." }
        require(Regex("^[A-Fa-f0-9]{64}$").matches(sha256)) { "Container checksum must be SHA-256." }
        require(contentType.isNotBlank()) { "Container content type is required." }
    }
}

@Serializable
data class RootBackupManifest(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val createdAtEpochMillis: Long,
    val app: RootBackupAppIdentity,
    val selection: RootBackupSelection,
    val apks: List<RootBackupApkArtifact> = emptyList(),
    val entries: List<RootBackupEntry> = emptyList(),
    val containers: List<RootBackupContainerArtifact> = emptyList(),
    /** Categories the device/root service could not capture, with human-readable reasons. */
    val unavailable: Map<RootBackupCategory, String> = emptyMap(),
) {
    init {
        require(schemaVersion == CURRENT_SCHEMA_VERSION) { "Unsupported root backup manifest version." }
        require(createdAtEpochMillis > 0) { "Creation timestamp must be positive." }
        require(containers.map { it.archivePath }.distinct().size == containers.size) {
            "Nested archive container paths must be unique."
        }
        require(apks.map { it.archivePath }.distinct().size == apks.size) {
            "APK archive paths must be unique."
        }
        require(entries.map { it.archivePath }.distinct().size == entries.size) {
            "Archive entry paths must be unique."
        }
        require(apks.none { it.archivePath in entries.map(RootBackupEntry::archivePath) }) {
            "APK and data entries cannot share an archive path."
        }
        require(apks.isEmpty() || RootBackupCategory.APK in selection.categories) {
            "APK artifacts cannot be present when APK backup was not selected."
        }
        require(entries.all { it.category in selection.categories }) {
            "Archive entries must belong to selected backup categories."
        }
        require(apks.all { artifact -> artifact.containerPath == null || artifact.containerPath in containers.map { it.archivePath } }) {
            "APK artifact references an unknown nested archive."
        }
        require(entries.all { entry -> entry.containerPath == null || entry.containerPath in containers.map { it.archivePath } }) {
            "Data entry references an unknown nested archive."
        }
        require(unavailable.keys.all { it in selection.categories }) {
            "Unavailable categories must have been selected."
        }
        require(unavailable.values.all(String::isNotBlank)) {
            "Unavailable categories must include a reason."
        }
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}

/**
 * Resolves only well-known Android app-data roots. APK discovery is handled through
 * PackageManager/root-service APIs because /data/app paths are installation-specific.
 */
object RootBackupPathResolver {
    fun deviceRoot(category: RootBackupCategory, packageName: String, userId: Int): String? {
        require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
        require(userId >= 0) { "Android user ID cannot be negative." }

        val externalRoot = "/storage/emulated/$userId/Android"
        return when (category) {
            RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA ->
                "/data/user/$userId/$packageName"
            RootBackupCategory.DEVICE_ENCRYPTED_DATA ->
                "/data/user_de/$userId/$packageName"
            RootBackupCategory.EXTERNAL_DATA ->
                "$externalRoot/data/$packageName"
            RootBackupCategory.OBB ->
                "$externalRoot/obb/$packageName"
            RootBackupCategory.MEDIA ->
                "$externalRoot/media/$packageName"
            RootBackupCategory.APK,
            RootBackupCategory.RUNTIME_STATE -> null
        }
    }

    private val PACKAGE_NAME = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
}

/** Rejects absolute paths, traversal, empty segments, NULs and Windows-style separators. */
object ArchivePathSafety {
    fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith('/') || path.startsWith('\\')) return false
        if ('\\' in path || '\u0000' in path || ':' in path) return false
        val segments = path.split('/')
        return segments.all { segment ->
            segment.isNotEmpty() && segment != "." && segment != ".."
        }
    }
}

sealed interface RootBackupPreflightResult {
    data object Compatible : RootBackupPreflightResult
    data class Rejected(val reason: String) : RootBackupPreflightResult
    data class Warning(val reason: String) : RootBackupPreflightResult
}

/**
 * Conservative identity check before data replacement. A package with a different
 * signer is rejected; a version mismatch is surfaced as a warning, not silently ignored.
 */
object RootBackupRestorePreflight {
    fun check(source: RootBackupAppIdentity, target: RootBackupAppIdentity): RootBackupPreflightResult {
        if (source.packageName != target.packageName) {
            return RootBackupPreflightResult.Rejected("Package name does not match.")
        }
        if (source.signingCertificateSha256.equals(target.signingCertificateSha256, ignoreCase = true).not()) {
            return RootBackupPreflightResult.Rejected("Signing certificate does not match.")
        }
        if (source.userId != target.userId) {
            return RootBackupPreflightResult.Warning("Backup belongs to a different Android user profile.")
        }
        if (source.versionCode != target.versionCode) {
            return RootBackupPreflightResult.Warning("Installed app version differs from the backup.")
        }
        return RootBackupPreflightResult.Compatible
    }

    /**
     * Validates the archive's declared coverage before any install, stop, delete or write.
     * This is a metadata gate only; the archive bytes must still be checksum-verified separately.
     */
    fun checkArchive(
        manifest: RootBackupManifest,
        expectedPackageName: String,
        requestedCategories: Set<RootBackupCategory>,
        targetUserId: Int,
    ): RootBackupPreflightResult {
        if (expectedPackageName != manifest.app.packageName) {
            return RootBackupPreflightResult.Rejected("Backup package does not match the requested package.")
        }
        if (targetUserId < 0) {
            return RootBackupPreflightResult.Rejected("Target Android user ID is invalid.")
        }
        if (requestedCategories.isEmpty()) {
            return RootBackupPreflightResult.Rejected("No restore categories were selected.")
        }
        if (!manifest.selection.categories.containsAll(requestedCategories)) {
            return RootBackupPreflightResult.Rejected("The archive does not contain every requested category.")
        }
        val unavailable = requestedCategories.intersect(manifest.unavailable.keys)
        if (unavailable.isNotEmpty()) {
            val reasons = unavailable.sortedBy { it.name }.joinToString { category ->
                "${category.name}: ${manifest.unavailable[category]}"
            }
            return RootBackupPreflightResult.Rejected("Requested backup data is unavailable: $reasons")
        }
        if (RootBackupCategory.APK in requestedCategories && manifest.apks.isEmpty()) {
            return RootBackupPreflightResult.Rejected("The archive declares APK backup but contains no APK artifacts.")
        }
        if (manifest.containers.isEmpty()) {
            return RootBackupPreflightResult.Rejected("The archive does not declare any verified containers.")
        }
        val declaredContainers = manifest.containers.map { it.archivePath }.toSet()
        if (RootBackupCategory.APK in requestedCategories &&
            manifest.containers.none { it.archivePath == APK_CONTAINER_PATH && it.contentType == "application/zip" }) {
            return RootBackupPreflightResult.Rejected("The APK archive container is missing or has an unexpected content type.")
        }
        if (requestedCategories.any { it in DATA_CATEGORIES } &&
            manifest.containers.none { it.archivePath == DATA_CONTAINER_PATH && it.contentType == "application/x-tar" }) {
            return RootBackupPreflightResult.Rejected("The app-data TAR container is missing or has an unexpected content type.")
        }
        if (requestedCategories.any { it in DATA_CATEGORIES } &&
            manifest.entries.any { it.category in requestedCategories && it.containerPath !in declaredContainers }) {
            return RootBackupPreflightResult.Rejected("A requested data entry references an undeclared container.")
        }
        return if (manifest.app.userId != targetUserId) {
            RootBackupPreflightResult.Warning("Backup belongs to a different Android user profile.")
        } else {
            RootBackupPreflightResult.Compatible
        }
    }

    private const val APK_CONTAINER_PATH = "apks.zip"
    private const val DATA_CONTAINER_PATH = "data.tar"

    private val DATA_CATEGORIES = setOf(
        RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
        RootBackupCategory.DEVICE_ENCRYPTED_DATA,
        RootBackupCategory.EXTERNAL_DATA,
        RootBackupCategory.OBB,
        RootBackupCategory.MEDIA,
    )
}
