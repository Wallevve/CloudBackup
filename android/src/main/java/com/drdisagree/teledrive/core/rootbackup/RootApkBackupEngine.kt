package com.drdisagree.teledrive.core.rootbackup

import android.content.Context
import android.os.Process
import com.drdisagree.teledrive.feature.rootbackup.RootBackupApkArtifact
import com.drdisagree.teledrive.feature.rootbackup.RootBackupAppIdentity
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupContainerArtifact
import com.drdisagree.teledrive.feature.rootbackup.RootBackupManifest
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Root-backed package backup engine.
 *
 * The outer ZIP is a container: apks.zip holds base/split APKs and data.tar holds
 * CE/DE/Android data/OBB/media with POSIX metadata. Each nested archive is independently
 * checksummed and described by the root manifest. Restore remains fail-closed until its
 * archive preflight, safety snapshot and rollback implementation is complete.
 */
class RootApkBackupEngine(
    context: Context,
    private val rootClient: RootBackupRootServiceClient = RootBackupRootServiceClient(context),
) : RootBackupEngine {
    private val inventoryScanner = PackageInventoryScanner(context.applicationContext)

    override suspend fun backupApp(
        packageName: String,
        userId: Int,
        selection: RootBackupSelection,
        destination: OutputStream,
        onProgress: (BackupProgress) -> Unit
    ): RootBackupManifest {
        require(userId == Process.myUid() / ANDROID_PER_USER_RANGE) {
            "Backup is currently limited to the Android user running this app."
        }

        when (val root = rootClient.checkRootAccess()) {
            RootAccessState.Available -> Unit
            RootAccessState.NotInstalled -> error("A supported root manager is not installed.")
            RootAccessState.PermissionDenied -> error("Root permission was not granted.")
            is RootAccessState.Error -> error("Root service unavailable: ${root.message}")
        }

        val inventory = inventoryScanner.inspect(packageName)
        check(inventory.signingCertificateSha256.isNotEmpty()) {
            "PackageManager did not return a signing certificate for $packageName."
        }
        val signerFingerprint = inventory.signingCertificateSha256.let { digests ->
            if (digests.size == 1) digests.single()
            else MessageDigest.getInstance("SHA-256")
                .digest(digests.sorted().joinToString("").toByteArray(Charsets.UTF_8))
                .toHex()
        }
        val identity = RootBackupAppIdentity(
            packageName = inventory.packageName,
            userId = userId,
            uid = inventory.uid,
            versionCode = inventory.versionCode,
            versionName = inventory.versionName,
            signingCertificateSha256 = signerFingerprint
        )

        val apkArtifacts = mutableListOf<RootBackupApkArtifact>()
        val dataEntries = mutableListOf<com.drdisagree.teledrive.feature.rootbackup.RootBackupEntry>()
        val containers = mutableListOf<RootBackupContainerArtifact>()
        val unavailable = linkedMapOf<RootBackupCategory, String>()
        val zip = ZipOutputStream(destination)
        zip.setLevel(6)

        try {
            if (RootBackupCategory.APK in selection.categories) {
                zip.putNextEntry(ZipEntry(APK_CONTAINER_PATH))
                val apkArchive = rootClient.backupPackageApks(packageName, zip) { bytes ->
                    onProgress(
                        BackupProgress(packageName, RootBackupCategory.APK, bytes, null)
                    )
                }
                zip.closeEntry()
                check(apkArchive.apks.isNotEmpty()) { "APK archive contains no APK artifacts." }
                check(apkArchive.sourceApkBytes == apkArchive.apks.sumOf { it.sizeBytes }) {
                    "APK archive source byte count does not match its manifest."
                }
                apkArtifacts += apkArchive.apks.map { apk ->
                    RootBackupApkArtifact(
                        splitName = apk.splitName,
                        archivePath = apk.archivePath,
                        sha256 = apk.sha256,
                        containerPath = APK_CONTAINER_PATH
                    )
                }
                containers += RootBackupContainerArtifact(
                    archivePath = APK_CONTAINER_PATH,
                    sizeBytes = apkArchive.archiveBytes,
                    sha256 = apkArchive.archiveSha256,
                    contentType = "application/zip"
                )
            }

            val dataCategories = selection.categories.filterTo(linkedSetOf()) {
                it in DATA_CATEGORIES
            }
            if (dataCategories.isNotEmpty()) {
                zip.putNextEntry(ZipEntry(DATA_CONTAINER_PATH))
                val dataArchive = rootClient.backupPackageDataArchive(
                    packageName = packageName,
                    userId = userId,
                    categories = dataCategories,
                    destination = zip
                ) { bytes ->
                    onProgress(BackupProgress(packageName, null, bytes, null))
                }
                zip.closeEntry()
                dataEntries += dataArchive.entries.map { it.copy(containerPath = DATA_CONTAINER_PATH) }
                unavailable.putAll(dataArchive.unavailable)
                containers += RootBackupContainerArtifact(
                    archivePath = DATA_CONTAINER_PATH,
                    sizeBytes = dataArchive.archiveBytes,
                    sha256 = dataArchive.archiveSha256,
                    contentType = "application/x-tar"
                )
            }

            if (RootBackupCategory.RUNTIME_STATE in selection.categories) {
                unavailable[RootBackupCategory.RUNTIME_STATE] =
                    "Runtime permissions and app-ops export is not implemented yet."
            }

            val manifest = RootBackupManifest(
                createdAtEpochMillis = System.currentTimeMillis(),
                app = identity,
                selection = selection,
                apks = apkArtifacts,
                entries = dataEntries,
                containers = containers,
                unavailable = unavailable
            )
            val manifestBytes = Json { prettyPrint = true }.encodeToString(manifest)
                .toByteArray(Charsets.UTF_8)
            zip.putNextEntry(ZipEntry(BACKUP_MANIFEST_PATH))
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.finish()
            zip.flush()
            return manifest
        } catch (error: Throwable) {
            runCatching { zip.close() }
            throw error
        }
    }

    override suspend fun restoreApp(
        source: InputStream,
        expectedPackageName: String,
        targetUserId: Int,
        options: RestoreOptions,
        onProgress: (RestoreProgress) -> Unit
    ): RestoreResult {
        throw UnsupportedOperationException(
            "Restore is not enabled until archive preflight, safety snapshot and rollback are implemented."
        )
    }

    override suspend fun checkRootAccess(): RootAccessState = rootClient.checkRootAccess()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val ANDROID_PER_USER_RANGE = 100_000
        const val APK_CONTAINER_PATH = "apks.zip"
        const val DATA_CONTAINER_PATH = "data.tar"
        const val BACKUP_MANIFEST_PATH = "META-INF/elgani/backup-manifest.json"
        val DATA_CATEGORIES = setOf(
            RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
            RootBackupCategory.DEVICE_ENCRYPTED_DATA,
            RootBackupCategory.EXTERNAL_DATA,
            RootBackupCategory.OBB,
            RootBackupCategory.MEDIA
        )
    }
}
