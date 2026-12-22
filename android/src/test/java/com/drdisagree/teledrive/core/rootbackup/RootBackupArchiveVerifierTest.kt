package com.drdisagree.teledrive.core.rootbackup

import com.drdisagree.teledrive.feature.rootbackup.RootBackupApkArtifact
import com.drdisagree.teledrive.feature.rootbackup.RootBackupAppIdentity
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupContainerArtifact
import com.drdisagree.teledrive.feature.rootbackup.RootBackupManifest
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection
import com.drdisagree.teledrive.feature.rootbackup.RootBackupEntry
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class RootBackupArchiveVerifierTest {
    @Test
    fun verifiesApkContainerAndManifestChecksums() {
        val apkBytes = "test-apk-content".toByteArray()
        val nestedBytes = zipOf(
            "apks/base.apk" to apkBytes,
            RootBackupArchiveVerifier.APK_MANIFEST_PATH to "{}".toByteArray(),
        )
        val manifest = apkManifest(nestedBytes, apkBytes)
        val archive = outerArchive(nestedBytes, manifest)

        try {
            val verified = RootBackupArchiveVerifier().verify(
                archiveFile = archive,
                expectedPackageName = "com.example.app",
                requestedCategories = setOf(RootBackupCategory.APK),
            )
            assertEquals("com.example.app", verified.manifest.app.packageName)
            assertTrue(RootBackupCategory.APK in verified.verifiedCategories)
        } finally {
            archive.delete()
        }
    }

    @Test
    fun rejectsCorruptedNestedApkContainer() {
        val apkBytes = "test-apk-content".toByteArray()
        val nestedBytes = zipOf("apks/base.apk" to apkBytes)
        val manifest = apkManifest(nestedBytes, apkBytes).copy(
            containers = listOf(
                RootBackupContainerArtifact(
                    archivePath = RootBackupArchiveVerifier.APK_CONTAINER,
                    sizeBytes = nestedBytes.size.toLong(),
                    sha256 = "0".repeat(64),
                    contentType = "application/zip",
                )
            )
        )
        val archive = outerArchive(nestedBytes, manifest)

        try {
            val failure = runCatching {
                RootBackupArchiveVerifier().verify(
                    archiveFile = archive,
                    expectedPackageName = "com.example.app",
                    requestedCategories = setOf(RootBackupCategory.APK),
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        } finally {
            archive.delete()
        }
    }


    @Test
    fun verifiesWholeDataContainerWhenOnlyOneCategoryIsRequested() {
        val ceBytes = "credential-data".toByteArray()
        val deBytes = "device-data".toByteArray()
        val tarBytes = dataTarOf(
            "data/ce/settings.bin" to ceBytes,
            "data/de/device.bin" to deBytes,
        )
        val manifest = RootBackupManifest(
            createdAtEpochMillis = 1,
            app = RootBackupAppIdentity(
                packageName = "com.example.app",
                userId = 0,
                uid = 10123,
                versionCode = 1,
                signingCertificateSha256 = "a".repeat(64),
            ),
            selection = RootBackupSelection(
                setOf(
                    RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                    RootBackupCategory.DEVICE_ENCRYPTED_DATA,
                )
            ),
            entries = listOf(
                RootBackupEntry(
                    category = RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                    relativePath = "settings.bin",
                    archivePath = "data/ce/settings.bin",
                    sizeBytes = ceBytes.size.toLong(),
                    sha256 = digest(ceBytes),
                    fileType = "file",
                    containerPath = RootBackupArchiveVerifier.DATA_CONTAINER,
                ),
                RootBackupEntry(
                    category = RootBackupCategory.DEVICE_ENCRYPTED_DATA,
                    relativePath = "device.bin",
                    archivePath = "data/de/device.bin",
                    sizeBytes = deBytes.size.toLong(),
                    sha256 = digest(deBytes),
                    fileType = "file",
                    containerPath = RootBackupArchiveVerifier.DATA_CONTAINER,
                ),
            ),
            containers = listOf(
                RootBackupContainerArtifact(
                    archivePath = RootBackupArchiveVerifier.DATA_CONTAINER,
                    sizeBytes = tarBytes.size.toLong(),
                    sha256 = digest(tarBytes),
                    contentType = "application/x-tar",
                )
            ),
        )
        val archive = outerDataArchive(tarBytes, manifest)

        try {
            val verified = RootBackupArchiveVerifier().verify(
                archiveFile = archive,
                expectedPackageName = "com.example.app",
                requestedCategories = setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA),
            )
            assertEquals("com.example.app", verified.manifest.app.packageName)
            assertTrue(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA in verified.verifiedCategories)
        } finally {
            archive.delete()
        }
    }


    @Test
    fun rejectsSymlinkThatEscapesCategoryRoot() {
        val target = "../outside"
        val linkDigest = digest(target.toByteArray())
        val dataEntry = RootBackupEntry(
            category = RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
            relativePath = "escape",
            archivePath = "data/ce/escape",
            sizeBytes = 0,
            sha256 = linkDigest,
            fileType = "symlink",
            linkTarget = target,
            containerPath = RootBackupArchiveVerifier.DATA_CONTAINER,
        )
        val embeddedBytes = JSONObject()
            .put("schemaVersion", 1)
            .put("packageName", "com.example.app")
            .put("userId", 0)
            .put("categories", JSONArray(listOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA.name)))
            .put("entries", JSONArray().put(
                JSONObject()
                    .put("category", RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA.name)
                    .put("relativePath", "escape")
                    .put("archivePath", "data/ce/escape")
                    .put("sizeBytes", 0)
                    .put("sha256", linkDigest)
                    .put("type", "symlink")
                    .put("linkTarget", target)
            ))
            .put("unavailable", JSONObject())
            .toString()
            .toByteArray()
        val tarOutput = java.io.ByteArrayOutputStream()
        TarArchiveOutputStream(tarOutput).use { tar ->
            val link = TarArchiveEntry("data/ce/escape", TarArchiveEntry.LF_SYMLINK).apply {
                linkName = target
            }
            tar.putArchiveEntry(link)
            tar.closeArchiveEntry()
            val embedded = TarArchiveEntry(RootBackupArchiveVerifier.DATA_MANIFEST_PATH).apply {
                size = embeddedBytes.size.toLong()
            }
            tar.putArchiveEntry(embedded)
            tar.write(embeddedBytes)
            tar.closeArchiveEntry()
            tar.finish()
        }
        val tarBytes = tarOutput.toByteArray()
        val manifest = RootBackupManifest(
            createdAtEpochMillis = 1,
            app = RootBackupAppIdentity(
                packageName = "com.example.app",
                userId = 0,
                uid = 10123,
                versionCode = 1,
                signingCertificateSha256 = "a".repeat(64),
            ),
            selection = RootBackupSelection(setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA)),
            entries = listOf(dataEntry),
            containers = listOf(
                RootBackupContainerArtifact(
                    archivePath = RootBackupArchiveVerifier.DATA_CONTAINER,
                    sizeBytes = tarBytes.size.toLong(),
                    sha256 = digest(tarBytes),
                    contentType = "application/x-tar",
                )
            ),
        )
        val archive = outerDataArchive(tarBytes, manifest)
        try {
            val failure = runCatching {
                RootBackupArchiveVerifier().verify(
                    archiveFile = archive,
                    expectedPackageName = "com.example.app",
                    requestedCategories = setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA),
                )
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
        } finally {
            archive.delete()
        }
    }

    private fun dataTarOf(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        TarArchiveOutputStream(output).use { tar ->
            files.forEach { (path, bytes) ->
                val entry = TarArchiveEntry(path).apply { size = bytes.size.toLong() }
                tar.putArchiveEntry(entry)
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
            val manifestEntries = JSONArray()
            val categories = linkedSetOf<String>()
            files.forEach { (path, bytes) ->
                val parts = path.split('/')
                val category = when (parts.getOrNull(1)) {
                    "ce" -> RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA.name
                    "de" -> RootBackupCategory.DEVICE_ENCRYPTED_DATA.name
                    "android-data" -> RootBackupCategory.EXTERNAL_DATA.name
                    "obb" -> RootBackupCategory.OBB.name
                    "media" -> RootBackupCategory.MEDIA.name
                    else -> error("Unexpected test data path: $path")
                }
                categories += category
                manifestEntries.put(
                    JSONObject()
                        .put("category", category)
                        .put("relativePath", parts.drop(2).joinToString("/"))
                        .put("archivePath", path)
                        .put("sizeBytes", bytes.size)
                        .put("sha256", digest(bytes))
                        .put("type", "file")
                )
            }
            val embeddedBytes = JSONObject()
                .put("schemaVersion", 1)
                .put("packageName", "com.example.app")
                .put("userId", 0)
                .put("categories", JSONArray(categories))
                .put("entries", manifestEntries)
                .put("unavailable", JSONObject())
                .toString()
                .toByteArray()
            val manifestEntry = TarArchiveEntry(RootBackupArchiveVerifier.DATA_MANIFEST_PATH).apply {
                size = embeddedBytes.size.toLong()
            }
            tar.putArchiveEntry(manifestEntry)
            tar.write(embeddedBytes)
            tar.closeArchiveEntry()
            tar.finish()
        }
        return output.toByteArray()
    }

    private fun outerDataArchive(tarBytes: ByteArray, manifest: RootBackupManifest): File {
        val file = File.createTempFile("elgani-data-verifier-test-", ".zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(RootBackupArchiveVerifier.DATA_CONTAINER))
            zip.write(tarBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(RootBackupArchiveVerifier.MANIFEST_PATH))
            zip.write(Json { prettyPrint = true }.encodeToString(manifest).toByteArray())
            zip.closeEntry()
        }
        return file
    }

    private fun apkManifest(nestedBytes: ByteArray, apkBytes: ByteArray) = RootBackupManifest(
        createdAtEpochMillis = 1,
        app = RootBackupAppIdentity(
            packageName = "com.example.app",
            userId = 0,
            uid = 10123,
            versionCode = 1,
            signingCertificateSha256 = "a".repeat(64),
        ),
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
                sizeBytes = nestedBytes.size.toLong(),
                sha256 = digest(nestedBytes),
                contentType = "application/zip",
            )
        ),
    )

    private fun outerArchive(nestedBytes: ByteArray, manifest: RootBackupManifest): File {
        val file = File.createTempFile("elgani-verifier-test-", ".zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(RootBackupArchiveVerifier.APK_CONTAINER))
            zip.write(nestedBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(RootBackupArchiveVerifier.MANIFEST_PATH))
            zip.write(Json { prettyPrint = true }.encodeToString(manifest).toByteArray())
            zip.closeEntry()
        }
        return file
    }

    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = java.io.ByteArrayOutputStream()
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
