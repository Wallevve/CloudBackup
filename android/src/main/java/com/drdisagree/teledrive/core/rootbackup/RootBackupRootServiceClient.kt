package com.drdisagree.teledrive.core.rootbackup

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.topjohnwu.superuser.ipc.RootService
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.OutputStream
import java.security.MessageDigest
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Binds to the root process through libsu. Binding is scoped to each operation so a stale
 * binder is never treated as proof that root access is still available.
 */
class RootBackupRootServiceClient(context: Context) {
    private val appContext = context.applicationContext

    suspend fun checkRootAccess(): RootAccessState = try {
        withBoundService { service ->
            val rootState = withContext(Dispatchers.IO) {
                service.isRootProcess() && service.getEffectiveUid() == Process.ROOT_UID
            }
            if (rootState) RootAccessState.Available
            else RootAccessState.PermissionDenied
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: SecurityException) {
        RootAccessState.PermissionDenied
    } catch (error: Throwable) {
        RootAccessState.Error(error.message ?: "Unable to connect to the root service.")
    }

    suspend fun getAvailableAppDataRoots(packageName: String, userId: Int): List<String> {
        require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
        require(userId >= 0) { "Android user ID cannot be negative." }
        return withBoundService { service ->
            withContext(Dispatchers.IO) {
                service.getAvailableAppDataRoots(packageName, userId)
            }
        }
    }

    /**
     * Writes a ZIP containing base.apk, every split APK and a JSON checksum manifest.
     * Data is streamed through a pipe; APK contents are never buffered in app memory.
     *
     * The destination should be a temporary file/stream. Callers must discard it when this
     * method throws, because a failed pipe may already have written a partial archive.
     */
    suspend fun backupPackageApks(
        packageName: String,
        destination: OutputStream,
        onProgress: (archiveBytesWritten: Long) -> Unit = {}
    ): PackageApkArchiveResult {
        require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
        return withBoundService { service ->
            coroutineScope {
                val pipe = withContext(Dispatchers.IO) { ParcelFileDescriptor.createPipe() }
                val readSide = pipe[0]
                val writeSide = pipe[1]

                val copyJob = async(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseInputStream(readSide).use { input ->
                        val digest = MessageDigest.getInstance("SHA-256")
                        val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            destination.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            copied += count
                            onProgress(copied)
                        }
                        destination.flush()
                        ApkArchiveCopy(copied, digest.digest().toHex())
                    }
                }

                val rootJob = async(Dispatchers.IO) {
                    try {
                        service.writePackageApkArchive(packageName, writeSide)
                    } finally {
                        runCatching { writeSide.close() }
                    }
                }

                try {
                    val rootManifest = rootJob.await()
                    val copied = copyJob.await()
                    val manifest = JSONObject(rootManifest)
                    check(manifest.optInt("schemaVersion") == APK_ARCHIVE_SCHEMA_VERSION) {
                        "Unsupported APK archive manifest version."
                    }
                    check(manifest.optString("packageName") == packageName) {
                        "APK archive package identity does not match the request."
                    }
                    val apkArray = manifest.getJSONArray("apks")
                    val apks = buildList {
                        for (index in 0 until apkArray.length()) {
                            val item = apkArray.getJSONObject(index)
                            val archivePath = item.getString("archivePath")
                            check(com.drdisagree.teledrive.feature.rootbackup.ArchivePathSafety
                                .isSafeRelativePath(archivePath)) {
                                "Unsafe APK archive path in root manifest."
                            }
                            add(
                                PackageApkArchiveEntry(
                                    archivePath = archivePath,
                                    splitName = item.optString("splitName").takeUnless { it == "null" || it.isEmpty() },
                                    sizeBytes = item.getLong("sizeBytes"),
                                    sha256 = item.getString("sha256")
                                )
                            )
                        }
                    }
                    check(apks.isNotEmpty()) { "Root service returned an empty APK archive." }
                    PackageApkArchiveResult(
                        packageName = packageName,
                        sourceApkBytes = manifest.getLong("totalSourceBytes"),
                        archiveBytes = copied.bytes,
                        archiveSha256 = copied.sha256,
                        apks = apks
                    )
                } catch (error: Throwable) {
                    rootJob.cancel()
                    copyJob.cancel()
                    runCatching { readSide.close() }
                    runCatching { writeSide.close() }
                    if (error is CancellationException) throw error
                    throw IllegalStateException("APK archive streaming failed for $packageName.", error)
                }
            }
        }
    }


    /**
     * Streams selected app-data roots as a metadata-preserving POSIX/PAX tar archive.
     * The root service accepts only package/user/category identifiers, never caller paths.
     */
    suspend fun backupPackageDataArchive(
        packageName: String,
        userId: Int,
        categories: Set<RootBackupCategory>,
        destination: OutputStream,
        onProgress: (archiveBytesWritten: Long) -> Unit = {}
    ): PackageDataArchiveResult {
        require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
        require(userId >= 0) { "Android user ID cannot be negative." }
        require(categories.isNotEmpty()) { "At least one data category must be selected." }
        require(categories.none { it == RootBackupCategory.APK || it == RootBackupCategory.RUNTIME_STATE }) {
            "Only filesystem data categories can be sent to the data archive service."
        }

        return withBoundService { service ->
            coroutineScope {
                val pipe = withContext(Dispatchers.IO) { ParcelFileDescriptor.createPipe() }
                val readSide = pipe[0]
                val writeSide = pipe[1]
                val copyJob = async(Dispatchers.IO) {
                    ParcelFileDescriptor.AutoCloseInputStream(readSide).use { input ->
                        val digest = MessageDigest.getInstance("SHA-256")
                        val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            destination.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                            copied += count
                            onProgress(copied)
                        }
                        destination.flush()
                        ApkArchiveCopy(copied, digest.digest().toHex())
                    }
                }
                val rootJob = async(Dispatchers.IO) {
                    try {
                        service.writePackageDataArchive(
                            packageName,
                            userId,
                            categories.map { it.name }.toTypedArray(),
                            writeSide
                        )
                    } finally {
                        runCatching { writeSide.close() }
                    }
                }

                try {
                    val rootManifest = rootJob.await()
                    val copied = copyJob.await()
                    val manifest = JSONObject(rootManifest)
                    check(manifest.optInt("schemaVersion") == DATA_ARCHIVE_SCHEMA_VERSION) {
                        "Unsupported app-data archive manifest version."
                    }
                    check(manifest.optString("packageName") == packageName &&
                        manifest.optInt("userId", -1) == userId) {
                        "App-data archive identity does not match the request."
                    }
                    val returnedCategories = manifest.getJSONArray("categories")
                    val returnedSet = buildSet {
                        for (index in 0 until returnedCategories.length()) {
                            add(RootBackupCategory.valueOf(returnedCategories.getString(index)))
                        }
                    }
                    check(returnedSet == categories) { "App-data archive category selection mismatch." }

                    val rawEntries = manifest.getJSONArray("entries")
                    val entries = buildList {
                        for (index in 0 until rawEntries.length()) {
                            val item = rawEntries.getJSONObject(index)
                            val archivePath = item.getString("archivePath")
                            val relativePath = item.getString("relativePath")
                            check(com.drdisagree.teledrive.feature.rootbackup.ArchivePathSafety
                                .isSafeRelativePath(archivePath) &&
                                com.drdisagree.teledrive.feature.rootbackup.ArchivePathSafety
                                    .isSafeRelativePath(relativePath)) {
                                "Unsafe path in app-data archive manifest."
                            }
                            val category = RootBackupCategory.valueOf(item.getString("category"))
                            check(category in categories) { "Unselected category found in app-data archive." }
                            val type = item.optString("type")
                            val linkTarget = if (item.isNull("linkTarget")) null else item.getString("linkTarget")
                            add(
                                RootBackupEntry(
                                    category = category,
                                    relativePath = relativePath,
                                    archivePath = archivePath,
                                    sizeBytes = item.getLong("sizeBytes"),
                                    sha256 = item.getString("sha256"),
                                    mode = item.optInt("mode").takeIf { item.has("mode") },
                                    ownerUid = item.optInt("ownerUid").takeIf { item.has("ownerUid") },
                                    selinuxContext = if (item.isNull("selinuxContext")) null else item.getString("selinuxContext"),
                                    ownerGid = item.optInt("ownerGid").takeIf { item.has("ownerGid") },
                                    modifiedTimeEpochMillis = item.optLong("modifiedTimeEpochMillis").takeIf { item.has("modifiedTimeEpochMillis") },
                                    fileType = type.takeIf { it.isNotBlank() },
                                    linkTarget = linkTarget,
                                    containerPath = DATA_ARCHIVE_CONTAINER_PATH
                                )
                            )
                        }
                    }
                    val rawUnavailable = manifest.optJSONObject("unavailable") ?: JSONObject()
                    val unavailable = buildMap {
                        rawUnavailable.keys().forEach { key ->
                            put(RootBackupCategory.valueOf(key), rawUnavailable.getString(key))
                        }
                    }
                    PackageDataArchiveResult(
                        packageName = packageName,
                        userId = userId,
                        archiveBytes = copied.bytes,
                        archiveSha256 = copied.sha256,
                        entries = entries,
                        unavailable = unavailable
                    )
                } catch (error: Throwable) {
                    rootJob.cancel()
                    copyJob.cancel()
                    runCatching { readSide.close() }
                    runCatching { writeSide.close() }
                    if (error is CancellationException) throw error
                    throw IllegalStateException("App-data archive streaming failed for $packageName.", error)
                }
            }
        }
    }

    private suspend fun <T> withBoundService(block: suspend (IRootBackupService) -> T): T {
        val bound = bind()
        return try {
            block(bound.service)
        } finally {
            withContext(Dispatchers.Main.immediate) {
                if (bound.released.compareAndSet(false, true)) {
                    runCatching { RootService.unbind(bound.connection) }
                }
            }
        }
    }

    private suspend fun bind(): BoundService = withContext(Dispatchers.Main.immediate) {
        withTimeout(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val released = AtomicBoolean(false)
                lateinit var connection: ServiceConnection
                connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        if (!continuation.isActive) {
                            release()
                            return
                        }
                        val service = IRootBackupService.Stub.asInterface(binder)
                        continuation.resume(BoundService(service, connection, released))
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IllegalStateException("Root service disconnected.")
                            )
                        }
                        release()
                    }

                    override fun onBindingDied(name: ComponentName) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IllegalStateException("Root service binding died.")
                            )
                        }
                        release()
                    }

                    override fun onNullBinding(name: ComponentName) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IllegalStateException("Root service returned a null binding.")
                            )
                        }
                        release()
                    }

                    private fun release() {
                        if (released.compareAndSet(false, true)) {
                            runCatching { RootService.unbind(connection) }
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    if (released.compareAndSet(false, true)) {
                        runCatching { RootService.unbind(connection) }
                    }
                }

                try {
                    RootService.bind(
                        Intent(appContext, RootBackupRootService::class.java),
                        connection
                    )
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        }
    }

    private data class BoundService(
        val service: IRootBackupService,
        val connection: ServiceConnection,
        val released: AtomicBoolean
    )

    private data class ApkArchiveCopy(val bytes: Long, val sha256: String)

    private companion object {
        const val BIND_TIMEOUT_MS = 20_000L
        const val TRANSFER_BUFFER_SIZE = 128 * 1024
        const val APK_ARCHIVE_SCHEMA_VERSION = 1
        const val DATA_ARCHIVE_SCHEMA_VERSION = 1
        const val DATA_ARCHIVE_CONTAINER_PATH = "data.tar"
        val PACKAGE_NAME = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")

        fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}

data class PackageApkArchiveEntry(
    val archivePath: String,
    val splitName: String?,
    val sizeBytes: Long,
    val sha256: String
)

data class PackageApkArchiveResult(
    val packageName: String,
    val sourceApkBytes: Long,
    val archiveBytes: Long,
    val archiveSha256: String,
    val apks: List<PackageApkArchiveEntry>
)

data class PackageDataArchiveResult(
    val packageName: String,
    val userId: Int,
    val archiveBytes: Long,
    val archiveSha256: String,
    val entries: List<RootBackupEntry>,
    val unavailable: Map<RootBackupCategory, String>
)
