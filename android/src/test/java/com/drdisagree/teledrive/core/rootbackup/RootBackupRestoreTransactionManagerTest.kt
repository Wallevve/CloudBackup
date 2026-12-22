package com.drdisagree.teledrive.core.rootbackup

import com.drdisagree.teledrive.feature.rootbackup.RootBackupApkArtifact
import com.drdisagree.teledrive.feature.rootbackup.RootBackupAppIdentity
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupContainerArtifact
import com.drdisagree.teledrive.feature.rootbackup.RootBackupManifest
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RootBackupRestoreTransactionManagerTest {
    @Test
    fun snapshotMustBeVerifiedBeforeTransactionCanApplyOrRollback() = runBlocking {
        val fixture = createFixture()
        val directory = Files.createTempDirectory("elgani-transaction-test").toFile()
        try {
            val manager = RootBackupRestoreTransactionManager(directory, fixture.engine)
            val snapshot = manager.createSafetySnapshot(
                "com.example.app",
                0,
                RootBackupSelection(setOf(RootBackupCategory.APK)),
            )

            assertEquals(RestoreTransactionState.SNAPSHOT_READY, snapshot.state)
            assertTrue(manager.verifySafetySnapshot(snapshot.id))

            val applying = manager.markApplying(snapshot.id)
            assertEquals(RestoreTransactionState.APPLYING, applying.state)

            val rollback = manager.markRollbackRequired(snapshot.id, "Injected restore failure")
            assertEquals(RestoreTransactionState.ROLLBACK_REQUIRED, rollback.state)
            assertEquals(1, manager.pendingRecoveryTransactions().size)

            val rolledBack = manager.markRolledBack(snapshot.id)
            assertEquals(RestoreTransactionState.ROLLED_BACK, rolledBack.state)
            assertTrue(manager.pendingRecoveryTransactions().isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun corruptedSnapshotCannotEnterApplyingState() = runBlocking {
        val fixture = createFixture()
        val directory = Files.createTempDirectory("elgani-transaction-corrupt-test").toFile()
        try {
            val manager = RootBackupRestoreTransactionManager(directory, fixture.engine)
            val snapshot = manager.createSafetySnapshot(
                "com.example.app",
                0,
                RootBackupSelection(setOf(RootBackupCategory.APK)),
            )
            File(directory, snapshot.snapshotFileName).writeText("corrupted")

            assertFalse(manager.verifySafetySnapshot(snapshot.id))
            val failure = runCatching { manager.markApplying(snapshot.id) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(RestoreTransactionState.SNAPSHOT_READY, manager.getTransaction(snapshot.id)?.state)
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun createFixture(): Fixture {
        val apkBytes = "safety-snapshot-apk".toByteArray()
        val nested = zipOf("apks/base.apk" to apkBytes)
        val identity = RootBackupAppIdentity(
            packageName = "com.example.app",
            userId = 0,
            uid = 10123,
            versionCode = 7,
            signingCertificateSha256 = "a".repeat(64),
        )
        val manifest = RootBackupManifest(
            createdAtEpochMillis = 1,
            app = identity,
            selection = RootBackupSelection(setOf(RootBackupCategory.APK)),
            apks = listOf(
                RootBackupApkArtifact(
                    splitName = null,
                    archivePath = "apks/base.apk",
                    sha256 = digest(apkBytes),
                    containerPath = RootBackupArchiveVerifier.APK_CONTAINER,
                )
            ),
            containers = listOf(
                RootBackupContainerArtifact(
                    archivePath = RootBackupArchiveVerifier.APK_CONTAINER,
                    sizeBytes = nested.size.toLong(),
                    sha256 = digest(nested),
                    contentType = "application/zip",
                )
            ),
        )
        val outer = ByteArrayOutputStream()
        ZipOutputStream(outer).use { zip ->
            zip.putNextEntry(ZipEntry(RootBackupArchiveVerifier.APK_CONTAINER))
            zip.write(nested)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(RootBackupArchiveVerifier.MANIFEST_PATH))
            zip.write(Json.encodeToString(manifest).toByteArray())
            zip.closeEntry()
        }
        val archiveBytes = outer.toByteArray()
        val engine = object : RootBackupEngine {
            override suspend fun backupApp(
                packageName: String,
                userId: Int,
                selection: RootBackupSelection,
                destination: java.io.OutputStream,
                onProgress: (BackupProgress) -> Unit,
            ): RootBackupManifest {
                destination.write(archiveBytes)
                return manifest
            }

            override suspend fun restoreApp(
                source: java.io.InputStream,
                expectedPackageName: String,
                targetUserId: Int,
                options: RestoreOptions,
                onProgress: (RestoreProgress) -> Unit,
            ): RestoreResult = error("Not used in transaction manager test.")

            override suspend fun checkRootAccess(): RootAccessState = RootAccessState.Available
        }
        return Fixture(engine)
    }

    private data class Fixture(val engine: RootBackupEngine)

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
