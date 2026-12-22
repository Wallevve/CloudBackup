package com.drdisagree.teledrive.core.rootbackup

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupPathResolver
import com.topjohnwu.superuser.ipc.RootService
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Small, allow-listed root IPC surface.
 *
 * APK sources are resolved by PackageManager inside the privileged process. The app cannot
 * supply arbitrary source paths or shell arguments; it can only request an archive for a
 * syntactically valid installed package name.
 */
class RootBackupRootService : RootService() {
    override fun onBind(intent: Intent): IBinder = object : IRootBackupService.Stub() {
        override fun isRootProcess(): Boolean {
            enforceAppCaller()
            return Process.myUid() == Process.ROOT_UID
        }

        override fun getEffectiveUid(): Int {
            enforceAppCaller()
            return Process.myUid()
        }

        override fun getAvailableAppDataRoots(packageName: String, userId: Int): MutableList<String> {
            enforceAppCaller()
            check(Process.myUid() == Process.ROOT_UID) { "Root privileges are not active." }

            return buildList {
                val candidates = RootBackupCategory.values().mapNotNull { category ->
                    RootBackupPathResolver.deviceRoot(category, packageName, userId)
                }
                candidates.forEach { path ->
                    if (isExistingDirectory(path)) add(path)
                }
            }.toMutableList()
        }

        override fun writePackageDataArchive(
            packageName: String,
            userId: Int,
            categories: Array<out String>,
            destination: ParcelFileDescriptor
        ): String {
            enforceAppCaller()
            check(Process.myUid() == Process.ROOT_UID) { "Root privileges are not active." }
            require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
            require(userId >= 0) { "Android user ID cannot be negative." }
            return RootBackupDataArchiveWriter().write(packageName, userId, categories, destination)
        }

        override fun writePackageApkArchive(
            packageName: String,
            destination: ParcelFileDescriptor
        ): String {
            enforceAppCaller()
            check(Process.myUid() == Process.ROOT_UID) { "Root privileges are not active." }
            require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }

            // PackageManager is the authority for installed APK paths. No path is accepted
            // from the unprivileged caller.
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            val sources = resolveApkSources(appInfo)
            check(sources.isNotEmpty()) { "PackageManager returned no APK files for $packageName." }

            var totalSourceBytes = 0L
            val manifestEntries = JSONArray()
            val output = ParcelFileDescriptor.AutoCloseOutputStream(destination)
            ZipOutputStream(BufferedOutputStream(output, BUFFER_SIZE)).use { zip ->
                // APKs are already ZIP-compressed. Avoid wasting CPU recompressing them.
                zip.setLevel(Deflater.NO_COMPRESSION)

                sources.forEach { source ->
                    val file = validateApkFile(source.file)
                    val expectedLength = file.length()
                    val digest = MessageDigest.getInstance("SHA-256")
                    var copiedBytes = 0L

                    zip.putNextEntry(ZipEntry(source.archivePath))
                    FileInputStream(file).use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            zip.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            copiedBytes += count
                        }
                    }
                    zip.closeEntry()

                    check(copiedBytes == expectedLength) {
                        "APK changed or was truncated while being archived: ${source.archivePath}"
                    }
                    totalSourceBytes += copiedBytes
                    manifestEntries.put(
                        JSONObject()
                            .put("archivePath", source.archivePath)
                            .put("splitName", source.splitName ?: JSONObject.NULL)
                            .put("sizeBytes", copiedBytes)
                            .put("sha256", digest.digest().toHex())
                    )
                }

                val archiveManifest = JSONObject()
                    .put("schemaVersion", APK_ARCHIVE_SCHEMA_VERSION)
                    .put("packageName", packageName)
                    .put("totalSourceBytes", totalSourceBytes)
                    .put("apks", manifestEntries)
                zip.putNextEntry(ZipEntry(APK_ARCHIVE_MANIFEST_PATH))
                zip.write(archiveManifest.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.finish()
                return archiveManifest.toString()
            }
        }

        private fun resolveApkSources(appInfo: ApplicationInfo): List<ApkSource> {
            val result = mutableListOf<ApkSource>()
            appInfo.sourceDir?.takeIf(String::isNotBlank)?.let {
                result += ApkSource(File(it), "apks/base.apk", null)
            }

            val splitPaths = appInfo.splitSourceDirs.orEmpty()
            val splitNames = appInfo.splitNames.orEmpty()
            splitPaths.forEachIndexed { index, path ->
                val candidateName = splitNames.getOrNull(index)
                val safeName = candidateName
                    ?.takeIf { SPLIT_NAME.matches(it) }
                    ?: "split-${index + 1}"
                result += ApkSource(
                    file = File(path),
                    archivePath = "apks/splits/$safeName.apk",
                    splitName = candidateName
                )
            }
            check(result.map(ApkSource::archivePath).distinct().size == result.size) {
                "PackageManager returned duplicate APK split names."
            }
            return result
        }

        private fun validateApkFile(file: File): File {
            val absolute = file.absoluteFile
            val stat = Os.lstat(absolute.path)
            check(OsConstants.S_ISREG(stat.st_mode)) {
                "APK source is not a regular file: ${absolute.name}"
            }
            check(absolute.isFile && absolute.canRead()) {
                "APK source is missing or unreadable: ${absolute.name}"
            }
            return absolute
        }

        private fun enforceAppCaller() {
            val expectedUid = applicationInfo.uid
            check(Binder.getCallingUid() == expectedUid) {
                "Caller is not the owning application UID."
            }
        }

        private fun isExistingDirectory(path: String): Boolean = runCatching {
            val stat = Os.lstat(path)
            OsConstants.S_ISDIR(stat.st_mode)
        }.getOrDefault(false)
    }

    private data class ApkSource(
        val file: File,
        val archivePath: String,
        val splitName: String?
    )

    private companion object {
        const val BUFFER_SIZE = 128 * 1024
        const val APK_ARCHIVE_SCHEMA_VERSION = 1
        const val APK_ARCHIVE_MANIFEST_PATH = "META-INF/elgani/apk-manifest.json"
        val PACKAGE_NAME = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
        val SPLIT_NAME = Regex("^[A-Za-z0-9._-]+$")

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
