package com.drdisagree.teledrive.core.rootbackup

import android.content.Context
import android.os.Process
import com.drdisagree.teledrive.feature.rootbackup.RootBackupApkArtifact
import com.drdisagree.teledrive.feature.rootbackup.RootBackupAppIdentity
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupManifest
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * First concrete RootBackupEngine slice: APK and split-APK backup.
 *
 * Other categories and restore intentionally fail closed until their privileged archive
 * and rollback implementations are available. This prevents an APK-only archive from
 * being misrepresented as a complete app-data backup.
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
        require(selection.categories == setOf(RootBackupCategory.APK)) {
            "This engine currently supports APK and split-APK backup only."
        }
        require(userId == Process.myUid() / ANDROID_PER_USER_RANGE) {
            "APK inventory is currently limited to the Android user running this app."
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
        val signerFingerprint = inventory.signingCertificateSha256
            .let { digests ->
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

        val archive = rootClient.backupPackageApks(packageName, destination) { bytes ->
            onProgress(
                BackupProgress(
                    packageName = packageName,
                    category = RootBackupCategory.APK,
                    completedBytes = bytes,
                    totalBytes = null
                )
            )
        }

        check(archive.apks.isNotEmpty()) { "APK archive contains no APK artifacts." }
        check(archive.sourceApkBytes == archive.apks.sumOf { it.sizeBytes }) {
            "APK archive source byte count does not match its manifest."
        }

        return RootBackupManifest(
            createdAtEpochMillis = System.currentTimeMillis(),
            app = identity,
            selection = selection,
            apks = archive.apks.map { apk ->
                RootBackupApkArtifact(
                    splitName = apk.splitName,
                    archivePath = apk.archivePath,
                    sha256 = apk.sha256
                )
            }
        )
    }

    override suspend fun restoreApp(
        source: InputStream,
        expectedPackageName: String,
        targetUserId: Int,
        options: RestoreOptions,
        onProgress: (RestoreProgress) -> Unit
    ): RestoreResult {
        throw UnsupportedOperationException(
            "APK and app-data restore are not implemented in this integration stage."
        )
    }

    override suspend fun checkRootAccess(): RootAccessState = rootClient.checkRootAccess()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        // Android allocates app UIDs in 100,000-UID blocks per user/profile.
        // UserHandle's identifier accessor is hidden from the public SDK.
        const val ANDROID_PER_USER_RANGE = 100_000
    }
}
