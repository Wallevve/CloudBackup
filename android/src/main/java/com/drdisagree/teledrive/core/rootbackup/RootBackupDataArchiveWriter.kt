package com.drdisagree.teledrive.core.rootbackup

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.drdisagree.teledrive.feature.rootbackup.ArchivePathSafety
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Date

/**
 * Streams app data into a POSIX/PAX tar from the privileged process.
 *
 * Only package-scoped roots from RootBackupPathResolver are accepted. Symlinks are archived
 * as links and are never traversed. Regular files are opened with O_NOFOLLOW and fstat'd
 * before copying so a swapped symlink cannot redirect the privileged reader.
 */
internal class RootBackupDataArchiveWriter {
    fun write(
        packageName: String,
        userId: Int,
        selectedCategories: Array<out String>,
        destination: ParcelFileDescriptor,
    ): String {
        val categories = selectedCategories.map { value ->
            runCatching { RootBackupCategory.valueOf(value) }
                .getOrElse { throw IllegalArgumentException("Unknown backup category: $value") }
        }.toSet()
        require(categories.isNotEmpty()) { "At least one data category must be selected." }
        require(RootBackupCategory.APK !in categories && RootBackupCategory.RUNTIME_STATE !in categories) {
            "APK and runtime state are not data archive categories."
        }

        val selection = com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection(categories)
        val plan = RootBackupDataSourcePlanner.plan(packageName, userId, selection)
        val manifestEntries = JSONArray()
        val unavailable = JSONObject()
        val output = ParcelFileDescriptor.AutoCloseOutputStream(destination)

        TarArchiveOutputStream(BufferedOutputStream(output, BUFFER_SIZE)).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            tar.setAddPaxHeadersForNonAsciiNames(true)

            for (candidate in plan.sources) {
                val root = File(candidate.devicePath)
                val rootStat = runCatching { Os.lstat(root.path) }.getOrNull()
                if (rootStat == null || !OsConstants.S_ISDIR(rootStat.st_mode)) {
                    if (candidate.required) {
                        error("Required CE data directory is missing or invalid for $packageName.")
                    }
                    unavailable.put(candidate.category.name, "Selected data directory is not present.")
                    continue
                }

                val categoryPath = archiveCategoryPath(candidate.category)
                try {
                    // Preflight the entire category before writing any TAR entries. This avoids
                    // producing a deceptively partial category when a special node is present.
                    validateTree(root, root)
                } catch (error: UnsupportedFileTypeException) {
                    if (candidate.required) throw error
                    unavailable.put(candidate.category.name, error.message ?: "Unsupported filesystem entry.")
                    continue
                }

                val rootEntry = TarArchiveEntry("data/$categoryPath/", true).apply {
                    applyMetadata(this, rootStat, root.path)
                }
                tar.putArchiveEntry(rootEntry)
                tar.closeArchiveEntry()

                // If the tree changes after preflight, fail the whole archive rather than
                // silently retaining a partially written category.
                appendDirectory(
                    tar = tar,
                    root = root,
                    current = root,
                    category = candidate.category,
                    categoryPath = categoryPath,
                    manifestEntries = manifestEntries,
                )
            }

            val manifest = JSONObject()
                .put("schemaVersion", DATA_ARCHIVE_SCHEMA_VERSION)
                .put("packageName", packageName)
                .put("userId", userId)
                .put("categories", JSONArray(categories.map { it.name }))
                .put("entries", manifestEntries)
                .put("unavailable", unavailable)

            val bytes = manifest.toString().toByteArray(Charsets.UTF_8)
            val manifestEntry = TarArchiveEntry(DATA_ARCHIVE_MANIFEST_PATH).apply {
                size = bytes.size.toLong()
                mode = FILE_MODE
                setUserId(0L)
                setGroupId(0L)
                modTime = Date()
            }
            tar.putArchiveEntry(manifestEntry)
            tar.write(bytes)
            tar.closeArchiveEntry()
            tar.finish()
            return manifest.toString()
        }
    }

    /**
     * Walks without following symlinks and rejects special nodes before any bytes for the
     * category are committed to the TAR stream. A later filesystem race is handled fail-closed
     * by appendDirectory(), which aborts the complete backup.
     */
    private fun validateTree(root: File, current: File) {
        val childNames = current.list()?.sorted()
            ?: throw IllegalStateException("Unable to list app-data directory: ${current.path}")
        for (childName in childNames) {
            require(childName.isNotEmpty() && childName != "." && childName != ".." &&
                '/' !in childName && '\\' !in childName && '\u0000' !in childName) {
                "Unsafe filesystem entry name."
            }
            val child = File(current, childName)
            val stat = Os.lstat(child.path)
            when {
                OsConstants.S_ISDIR(stat.st_mode) -> validateTree(root, child)
                OsConstants.S_ISLNK(stat.st_mode) -> Unit
                OsConstants.S_ISREG(stat.st_mode) -> Unit
                else -> throw UnsupportedFileTypeException(
                    "Category contains a socket, FIFO, or device node that cannot be safely restored: ${child.relativeTo(root).invariantSeparatorsPath}"
                )
            }
        }
    }

    private fun appendDirectory(
        tar: TarArchiveOutputStream,
        root: File,
        current: File,
        category: RootBackupCategory,
        categoryPath: String,
        manifestEntries: JSONArray,
    ) {
        val childNames = current.list()?.sorted()
            ?: throw IllegalStateException("Unable to list app-data directory: ${current.path}")
        for (childName in childNames) {
            require(childName.isNotEmpty() && childName != "." && childName != ".." &&
                '/' !in childName && '\\' !in childName && '\u0000' !in childName) {
                "Unsafe filesystem entry name."
            }
            val child = File(current, childName)
            val stat = Os.lstat(child.path)
            val relativePath = child.relativeTo(root).invariantSeparatorsPath
            require(ArchivePathSafety.isSafeRelativePath(relativePath)) { "Unsafe app-data relative path." }
            val archivePath = "data/$categoryPath/$relativePath"

            when {
                OsConstants.S_ISDIR(stat.st_mode) -> {
                    val entry = TarArchiveEntry("$archivePath/", true).apply {
                        applyMetadata(this, stat, child.path)
                    }
                    tar.putArchiveEntry(entry)
                    tar.closeArchiveEntry()
                    manifestEntries.put(
                        entryManifest(category, relativePath, archivePath, 0L, sha256(ByteArray(0)), stat, child.path)
                            .put("type", "directory")
                    )
                    appendDirectory(tar, root, child, category, categoryPath, manifestEntries)
                }
                OsConstants.S_ISLNK(stat.st_mode) -> {
                    val linkTarget = Os.readlink(child.path)
                    val linkBytes = linkTarget.toByteArray(Charsets.UTF_8)
                    val entry = TarArchiveEntry(archivePath, TarArchiveEntry.LF_SYMLINK).apply {
                        linkName = linkTarget
                        applyMetadata(this, stat, child.path)
                    }
                    tar.putArchiveEntry(entry)
                    tar.closeArchiveEntry()
                    manifestEntries.put(
                        entryManifest(category, relativePath, archivePath, 0L, sha256(linkBytes), stat, child.path)
                            .put("type", "symlink")
                            .put("linkTarget", linkTarget)
                    )
                }
                OsConstants.S_ISREG(stat.st_mode) -> {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var copied = 0L
                    val fd = Os.open(
                        child.path,
                        OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW,
                        0
                    )
                    try {
                        val openedStat = Os.fstat(fd)
                        check(OsConstants.S_ISREG(openedStat.st_mode) &&
                            openedStat.st_dev == stat.st_dev && openedStat.st_ino == stat.st_ino) {
                            "App-data file changed before it could be read: $relativePath"
                        }
                        val entry = TarArchiveEntry(archivePath).apply {
                            size = openedStat.st_size
                            applyMetadata(this, openedStat, child.path)
                        }
                        tar.putArchiveEntry(entry)
                        FileInputStream(fd).use { input ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) continue
                                tar.write(buffer, 0, count)
                                digest.update(buffer, 0, count)
                                copied += count
                            }
                        }
                        check(copied == openedStat.st_size) { "File changed while being archived: $relativePath" }
                        val after = Os.lstat(child.path)
                        check(after.st_dev == openedStat.st_dev && after.st_ino == openedStat.st_ino &&
                            after.st_size == openedStat.st_size && after.st_mtime == openedStat.st_mtime) {
                            "File changed while being archived: $relativePath"
                        }
                        tar.closeArchiveEntry()
                        manifestEntries.put(
                            entryManifest(category, relativePath, archivePath, copied, digest.digest().toHex(), openedStat, child.path)
                                .put("type", "file")
                        )
                    } catch (error: Throwable) {
                        runCatching { Os.close(fd) }
                        throw error
                    }
                }
                else -> throw UnsupportedFileTypeException(
                    "Category contains a socket, FIFO, or device node that cannot be safely restored: $relativePath"
                )
            }
        }
    }

    private fun entryManifest(
        category: RootBackupCategory,
        relativePath: String,
        archivePath: String,
        size: Long,
        sha256: String,
        stat: android.system.StructStat,
        path: String,
    ) = JSONObject()
        .put("category", category.name)
        .put("relativePath", relativePath)
        .put("archivePath", archivePath)
        .put("sizeBytes", size)
        .put("sha256", sha256)
        .put("mode", stat.st_mode)
        .put("ownerUid", stat.st_uid)
        .put("ownerGid", stat.st_gid)
        .put("modifiedTimeEpochMillis", stat.st_mtime * 1000L)
        .put("selinuxContext", readSelinuxContext(path) ?: JSONObject.NULL)

    private fun applyMetadata(entry: TarArchiveEntry, stat: android.system.StructStat, path: String) {
        entry.mode = stat.st_mode and MODE_MASK
        entry.setUserId(stat.st_uid.toLong())
        entry.setGroupId(stat.st_gid.toLong())
        entry.modTime = Date(stat.st_mtime * 1000L)
        readSelinuxContext(path)?.let { context ->
            entry.addPaxHeader(SELINUX_PAX_HEADER, context)
        }
    }

    private fun readSelinuxContext(path: String): String? = runCatching {
        Os.getxattr(path, SELINUX_XATTR).toString(Charsets.UTF_8).trimEnd('\u0000')
    }.getOrNull()?.takeIf(String::isNotBlank)

    private fun archiveCategoryPath(category: RootBackupCategory): String = when (category) {
        RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA -> "ce"
        RootBackupCategory.DEVICE_ENCRYPTED_DATA -> "de"
        RootBackupCategory.EXTERNAL_DATA -> "android-data"
        RootBackupCategory.OBB -> "obb"
        RootBackupCategory.MEDIA -> "media"
        else -> error("Unsupported data category: $category")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private class UnsupportedFileTypeException(message: String) : Exception(message)

    private companion object {
        const val BUFFER_SIZE = 128 * 1024
        const val DATA_ARCHIVE_SCHEMA_VERSION = 1
        const val DATA_ARCHIVE_MANIFEST_PATH = "META-INF/elgani/data-manifest.json"
        const val SELINUX_XATTR = "security.selinux"
        const val SELINUX_PAX_HEADER = "SCHILY.xattr.security.selinux"
        const val MODE_MASK = 0xFFF
        const val FILE_MODE = 0x180
    }
}
