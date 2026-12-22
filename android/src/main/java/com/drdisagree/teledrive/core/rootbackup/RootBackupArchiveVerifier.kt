package com.drdisagree.teledrive.core.rootbackup

import com.drdisagree.teledrive.feature.rootbackup.ArchivePathSafety
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupManifest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import org.json.JSONObject
import org.json.JSONArray
import java.util.zip.ZipFile

/**
 * Read-only restore gate. It validates the complete outer ZIP and every selected nested
 * container before any root operation is allowed to stop, install, delete or overwrite data.
 *
 * Archives are inspected from files so large app backups are never loaded into heap memory.
 */
class RootBackupArchiveVerifier(
    private val maxArchiveBytes: Long = DEFAULT_MAX_ARCHIVE_BYTES,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    data class VerifiedArchive(val manifest: RootBackupManifest, val verifiedCategories: Set<RootBackupCategory>)

    fun verify(
        archiveFile: File,
        expectedPackageName: String,
        requestedCategories: Set<RootBackupCategory>,
    ): VerifiedArchive {
        require(archiveFile.isFile && archiveFile.canRead()) { "Backup archive is not readable." }
        require(archiveFile.length() in 1..maxArchiveBytes) { "Backup archive exceeds the configured size limit." }
        require(requestedCategories.isNotEmpty()) { "No restore categories were selected." }

        ZipFile(archiveFile).use { outer ->
            val outerEntries = outer.entries().asSequence().toList()
            require(outerEntries.size <= maxEntries) { "Backup archive contains too many entries." }
            val names = HashSet<String>()
            outerEntries.forEach { entry ->
                require(ArchivePathSafety.isSafeRelativePath(entry.name.removeSuffix("/"))) {
                    "Unsafe path in outer backup archive."
                }
                require(names.add(entry.name)) { "Duplicate path in outer backup archive: ${entry.name}" }
                require(!entry.isDirectory) { "Unexpected directory entry in outer backup archive." }
                require(entry.size >= 0 && entry.size <= maxArchiveBytes) { "Invalid outer archive entry size." }
            }

            val manifestEntry = outer.getEntry(MANIFEST_PATH)
                ?: error("Backup manifest is missing.")
            val manifestText = outer.getInputStream(manifestEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val manifest = Json { ignoreUnknownKeys = false }.decodeFromString<RootBackupManifest>(manifestText)
            require(manifest.app.packageName == expectedPackageName) { "Backup package identity does not match." }
            require(manifest.selection.categories.containsAll(requestedCategories)) {
                "Backup does not include every requested category."
            }
            val unavailable = requestedCategories.intersect(manifest.unavailable.keys)
            require(unavailable.isEmpty()) { "One or more requested categories are unavailable in this backup." }

            val requiredContainers = manifest.containers.filter { container ->
                (container.archivePath == APK_CONTAINER && RootBackupCategory.APK in requestedCategories) ||
                    (container.archivePath == DATA_CONTAINER && requestedCategories.any { it in DATA_CATEGORIES })
            }
            require(requiredContainers.isNotEmpty()) { "No nested archive matches the requested restore categories." }

            requiredContainers.forEach { container ->
                val nested = outer.getEntry(container.archivePath)
                    ?: error("Nested archive is missing: ${container.archivePath}")
                require(container.sizeBytes in 1..maxArchiveBytes) { "Nested archive exceeds the configured size limit." }
                require(nested.size == container.sizeBytes) { "Nested archive size mismatch: ${container.archivePath}" }
                val digest = outer.getInputStream(nested).use { sha256(it, maxArchiveBytes) }
                require(digest == container.sha256.lowercase()) {
                    "Nested archive checksum mismatch: ${container.archivePath}"
                }
                when (container.archivePath) {
                    APK_CONTAINER -> verifyApkArchive(outer, nested, manifest)
                    DATA_CONTAINER -> verifyDataArchive(outer, nested, manifest)
                    else -> error("Unsupported nested archive container.")
                }
            }

            return VerifiedArchive(manifest, requestedCategories)
        }
    }

    private fun verifyApkArchive(
        outer: ZipFile,
        nested: java.util.zip.ZipEntry,
        manifest: RootBackupManifest,
    ) {
        val expected = manifest.apks.filter { it.containerPath == APK_CONTAINER || it.containerPath == null }
            .associateBy { it.archivePath }
        require(expected.isNotEmpty()) { "APK manifest contains no APK artifacts." }
        val temp = File.createTempFile("elgani-apks-", ".zip")
        try {
            outer.getInputStream(nested).use { input -> temp.outputStream().use { copyBounded(input, it, maxArchiveBytes) } }
            ZipFile(temp).use { zip ->
                val actual = zip.entries().asSequence()
                    .filterNot { it.isDirectory || it.name == APK_MANIFEST_PATH }
                    .associateBy { it.name }
                require(actual.keys == expected.keys) { "APK archive entries do not match the backup manifest." }
                actual.forEach { (path, entry) ->
                    require(ArchivePathSafety.isSafeRelativePath(path)) { "Unsafe APK path." }
                    require(entry.size >= 0) { "APK entry has an unknown size." }
                    val artifact = expected.getValue(path)
                    val digest = zip.getInputStream(entry).use { sha256(it, maxArchiveBytes) }
                    require(digest == artifact.sha256.lowercase()) { "APK checksum mismatch: $path" }
                }
            }
        } finally {
            temp.delete()
        }
    }

    private fun verifyDataArchive(
        outer: ZipFile,
        nested: java.util.zip.ZipEntry,
        manifest: RootBackupManifest,
    ) {
        // Validate the complete TAR against the complete manifest, even when the user
        // requested only a subset of categories for restore. Filtering expected entries
        // here incorrectly rejected valid archives as soon as an unrequested category
        // appeared in the same TAR.
        val expected = manifest.entries.associateBy { it.archivePath }
        val temp = File.createTempFile("elgani-data-", ".tar")
        try {
            outer.getInputStream(nested).use { input -> temp.outputStream().use { copyBounded(input, it, maxArchiveBytes) } }
            val found = HashSet<String>()
            var totalBytes = 0L
            var embeddedManifest: String? = null
            val seenCategoryRoots = HashSet<String>()
            val categoryRootEntries = setOf("data/ce", "data/de", "data/android-data", "data/obb", "data/media")
            TarArchiveInputStream(BufferedInputStream(FileInputStream(temp))).use { tar ->
                var entry = tar.nextTarEntry
                var count = 0
                while (entry != null) {
                    count++
                    require(count <= maxEntries) { "Data archive contains too many entries." }
                    val path = entry.name.removeSuffix("/")
                    require(ArchivePathSafety.isSafeRelativePath(path)) { "Unsafe path in data TAR." }
                    if (path == DATA_MANIFEST_PATH) {
                        require(embeddedManifest == null && entry.isFile) {
                            "Duplicate or invalid embedded data manifest."
                        }
                        require(entry.size in 1..(4L * 1024 * 1024)) {
                            "Embedded data manifest has an invalid size."
                        }
                        embeddedManifest = tar.readBytesBounded(entry.size)
                    } else if (entry.isDirectory && path in categoryRootEntries) {
                        require(seenCategoryRoots.add(path)) { "Duplicate data category root: $path" }
                    } else {
                        val metadata = expected[path]
                            ?: error("Unexpected data entry in archive: $path")
                        require(found.add(path)) { "Duplicate data entry: $path" }
                        when {
                            entry.isDirectory -> require(metadata.fileType == "directory" || metadata.fileType == null)
                            entry.isSymbolicLink -> {
                                require(metadata.fileType == "symlink")
                                require(isSafeSymlinkTarget(entry.linkName)) {
                                    "Symlink target escapes its app-data category: $path"
                                }
                                require(entry.linkName == metadata.linkTarget) { "Symlink target mismatch: $path" }
                                val linkDigest = MessageDigest.getInstance("SHA-256")
                                    .digest(entry.linkName.toByteArray(Charsets.UTF_8))
                                    .joinToString("") { "%02x".format(it) }
                                require(linkDigest == metadata.sha256.lowercase()) { "Symlink checksum mismatch: $path" }
                            }
                            entry.isFile -> {
                                require(metadata.fileType == "file" || metadata.fileType == null)
                                require(entry.size == metadata.sizeBytes) { "Data entry size mismatch: $path" }
                                totalBytes += entry.size
                                require(totalBytes <= maxArchiveBytes) { "Expanded data exceeds the configured size limit." }
                                val digest = sha256(tar, maxArchiveBytes)
                                require(digest == metadata.sha256.lowercase()) { "Data entry checksum mismatch: $path" }
                            }
                            else -> error("Unsupported special file type in data TAR: $path")
                        }
                    }
                    entry = tar.nextTarEntry
                }
            }
            val manifestBytes = embeddedManifest
                ?: error("Data archive manifest is missing.")
            require(found == expected.keys) { "Data archive is missing one or more manifest entries." }
            verifyEmbeddedDataManifest(manifestBytes, manifest)
        } finally {
            temp.delete()
        }
    }


    private fun verifyEmbeddedDataManifest(bytes: ByteArray, manifest: RootBackupManifest) {
        val embedded = JSONObject(bytes.toString(Charsets.UTF_8))
        require(embedded.optInt("schemaVersion", -1) == 1) {
            "Unsupported embedded data manifest version."
        }
        require(embedded.optString("packageName") == manifest.app.packageName) {
            "Embedded data manifest package mismatch."
        }
        require(embedded.optInt("userId", -1) == manifest.app.userId) {
            "Embedded data manifest user mismatch."
        }

        val categories = embedded.optJSONArray("categories")
            ?: error("Embedded data manifest categories are missing.")
        val embeddedCategories = buildSet {
            for (index in 0 until categories.length()) add(categories.getString(index))
        }
        val expectedCategories = manifest.selection.categories
            .filter { it in DATA_CATEGORIES }
            .map { it.name }
            .toSet()
        require(embeddedCategories == expectedCategories) {
            "Embedded data manifest category selection mismatch."
        }

        val entries = embedded.optJSONArray("entries")
            ?: error("Embedded data manifest entries are missing.")
        val embeddedEntries = HashMap<String, JSONObject>()
        for (index in 0 until entries.length()) {
            val item = entries.getJSONObject(index)
            val path = item.getString("archivePath")
            require(embeddedEntries.put(path, item) == null) {
                "Duplicate path in embedded data manifest: $path"
            }
        }
        val expectedEntries = manifest.entries.associateBy { it.archivePath }
        require(embeddedEntries.keys == expectedEntries.keys) {
            "Embedded data manifest entries do not match the outer manifest."
        }
        expectedEntries.forEach { (path, expected) ->
            val actual = embeddedEntries.getValue(path)
            require(actual.getString("category") == expected.category.name &&
                actual.getString("relativePath") == expected.relativePath &&
                actual.getLong("sizeBytes") == expected.sizeBytes &&
                actual.getString("sha256").equals(expected.sha256, ignoreCase = true) &&
                actual.optString("type").ifBlank { "file" } == (expected.fileType ?: "file") &&
                (actual.optString("linkTarget").takeIf(String::isNotEmpty) == expected.linkTarget)) {
                "Embedded data manifest metadata mismatch: $path"
            }
        }
    }

    private fun isSafeSymlinkTarget(target: String): Boolean {
        if (target.isBlank() || target.startsWith('/') || target.startsWith('\\') ||
            '\\' in target || ':' in target || '\u0000' in target) return false
        var depth = 0
        for (segment in target.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    depth--
                    if (depth < 0) return false
                }
                else -> depth++
            }
        }
        return true
    }

    private fun TarArchiveInputStream.readBytesBounded(size: Long): ByteArray {
        require(size in 1..(4L * 1024 * 1024)) { "Embedded data manifest exceeds its size limit." }
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val count = read(bytes, offset, bytes.size - offset)
            require(count > 0) { "Embedded data manifest is truncated." }
            offset += count
        }
        return bytes
    }

    private fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream, limit: Long) {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            require(total <= limit) { "Nested archive exceeds the configured size limit." }
            output.write(buffer, 0, read)
        }
    }

    private fun sha256(input: java.io.InputStream, limit: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            require(total <= limit) { "Archive entry exceeds the configured size limit." }
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MANIFEST_PATH = "META-INF/elgani/backup-manifest.json"
        const val APK_CONTAINER = "apks.zip"
        const val DATA_CONTAINER = "data.tar"
        const val DATA_MANIFEST_PATH = "META-INF/elgani/data-manifest.json"
        const val APK_MANIFEST_PATH = "META-INF/elgani/apk-manifest.json"
        const val DEFAULT_MAX_ARCHIVE_BYTES = 20L * 1024 * 1024 * 1024
        const val DEFAULT_MAX_ENTRIES = 250_000
        const val BUFFER_SIZE = 128 * 1024
        val DATA_CATEGORIES = setOf(
            RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
            RootBackupCategory.DEVICE_ENCRYPTED_DATA,
            RootBackupCategory.EXTERNAL_DATA,
            RootBackupCategory.OBB,
            RootBackupCategory.MEDIA,
        )
    }
}
