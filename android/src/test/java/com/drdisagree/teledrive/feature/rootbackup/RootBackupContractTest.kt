package com.drdisagree.teledrive.feature.rootbackup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootBackupContractTest {
    @Test
    fun archivePathsRejectTraversalAndAbsolutePaths() {
        assertTrue(ArchivePathSafety.isSafeRelativePath("data/files/prefs.xml"))
        assertFalse(ArchivePathSafety.isSafeRelativePath("../outside"))
        assertFalse(ArchivePathSafety.isSafeRelativePath("data/../../outside"))
        assertFalse(ArchivePathSafety.isSafeRelativePath("/data/user/0/app"))
        assertFalse(ArchivePathSafety.isSafeRelativePath("data\\\\outside"))
        assertFalse(ArchivePathSafety.isSafeRelativePath("data//empty-segment"))
    }

    @Test
    fun appDataRootsAreResolvedPerAndroidUser() {
        assertEquals(
            "/data/user/10/com.example.app",
            RootBackupPathResolver.deviceRoot(
                RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                "com.example.app",
                10,
            ),
        )
        assertEquals(
            "/storage/emulated/10/Android/obb/com.example.app",
            RootBackupPathResolver.deviceRoot(RootBackupCategory.OBB, "com.example.app", 10),
        )
        assertEquals(
            null,
            RootBackupPathResolver.deviceRoot(RootBackupCategory.APK, "com.example.app", 10),
        )
    }

    @Test
    fun manifestRejectsEntriesOutsideSelectedCategories() {
        val failure = runCatching {
            RootBackupManifest(
                createdAtEpochMillis = 1,
                app = identity("a".repeat(64)),
                selection = RootBackupSelection(setOf(RootBackupCategory.APK)),
                entries = listOf(
                    RootBackupEntry(
                        category = RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                        relativePath = "databases",
                        archivePath = "data/databases",
                        sizeBytes = 10,
                        sha256 = "b".repeat(64),
                    ),
                ),
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun apkArtifactsRequireSafeArchivePathsAndSha256Digests() {
        val valid = RootBackupApkArtifact(
            splitName = null,
            archivePath = "apks/base.apk",
            sha256 = "a".repeat(64),
        )
        assertEquals("apks/base.apk", valid.archivePath)
        assertTrue(runCatching {
            RootBackupApkArtifact(
                splitName = "config.en",
                archivePath = "../base.apk",
                sha256 = "b".repeat(64),
            )
        }.isFailure)
        assertTrue(runCatching {
            RootBackupApkArtifact(
                splitName = "config.en",
                archivePath = "apks/split.apk",
                sha256 = "not-a-digest",
            )
        }.isFailure)
    }

    @Test
    fun apkArtifactsAreOnlyAllowedWhenApkBackupWasSelected() {
        assertTrue(runCatching {
            RootBackupManifest(
                createdAtEpochMillis = 1,
                app = identity("a".repeat(64)),
                selection = RootBackupSelection(setOf(RootBackupCategory.OBB)),
                apks = listOf(
                    RootBackupApkArtifact(
                        splitName = null,
                        archivePath = "apks/base.apk",
                        sha256 = "b".repeat(64),
                    ),
                ),
            )
        }.isFailure)
    }

    @Test
    fun appDataRootResolverRejectsUnsafePackageNamesAndUsers() {
        assertTrue(runCatching {
            RootBackupPathResolver.deviceRoot(
                RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                "../com.example.app",
                0,
            )
        }.isFailure)
        assertTrue(runCatching {
            RootBackupPathResolver.deviceRoot(
                RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                "com.example.app",
                -1,
            )
        }.isFailure)
    }

    @Test
    fun restoreRejectsDifferentSigningCertificate() {
        val original = identity("a".repeat(64))
        val differentSigner = identity("b".repeat(64))
        val result = RootBackupRestorePreflight.check(original, differentSigner)
        assertTrue(result is RootBackupPreflightResult.Rejected)
    }


    @Test
    fun dataEntriesPreserveFilesystemMetadataAndNestedContainer() {
        val entry = RootBackupEntry(
            category = RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
            relativePath = "files/prefs.xml",
            archivePath = "data/ce/files/prefs.xml",
            sizeBytes = 128,
            sha256 = "c".repeat(64),
            mode = 0x1A0,
            ownerUid = 10123,
            ownerGid = 10123,
            modifiedTimeEpochMillis = 1_700_000_000_000,
            fileType = "file",
            containerPath = "data.tar",
        )
        val manifest = RootBackupManifest(
            createdAtEpochMillis = 1,
            app = identity("a".repeat(64)),
            selection = RootBackupSelection(setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA)),
            entries = listOf(entry),
            containers = listOf(
                RootBackupContainerArtifact(
                    archivePath = "data.tar",
                    sizeBytes = 1024,
                    sha256 = "d".repeat(64),
                    contentType = "application/x-tar",
                )
            ),
        )
        assertEquals(10123, manifest.entries.single().ownerGid)
        assertEquals("data.tar", manifest.entries.single().containerPath)
    }

    @Test
    fun manifestRejectsUnknownNestedArchiveContainer() {
        assertTrue(runCatching {
            RootBackupManifest(
                createdAtEpochMillis = 1,
                app = identity("a".repeat(64)),
                selection = RootBackupSelection(setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA)),
                entries = listOf(
                    RootBackupEntry(
                        category = RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                        relativePath = "files",
                        archivePath = "data/ce/files",
                        sizeBytes = 0,
                        sha256 = "b".repeat(64),
                        containerPath = "missing.tar",
                    )
                ),
            )
        }.isFailure)
    }

    @Test
    fun restoreArchivePreflightRejectsUnselectedCategories() {
        val manifest = dataManifest()
        val result = RootBackupRestorePreflight.checkArchive(
            manifest = manifest,
            expectedPackageName = "com.example.app",
            requestedCategories = setOf(RootBackupCategory.APK),
            targetUserId = 0,
        )
        assertTrue(result is RootBackupPreflightResult.Rejected)
    }

    @Test
    fun restoreArchivePreflightRejectsUnavailableCategories() {
        val base = dataManifest()
        val manifest = base.copy(
            unavailable = mapOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA to "Source was not readable.")
        )
        val result = RootBackupRestorePreflight.checkArchive(
            manifest = manifest,
            expectedPackageName = "com.example.app",
            requestedCategories = setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA),
            targetUserId = 0,
        )
        assertTrue(result is RootBackupPreflightResult.Rejected)
    }

    @Test
    fun restoreArchivePreflightAcceptsDeclaredAndAvailableDataCategory() {
        val result = RootBackupRestorePreflight.checkArchive(
            manifest = dataManifest(),
            expectedPackageName = "com.example.app",
            requestedCategories = setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA),
            targetUserId = 0,
        )
        assertTrue(result is RootBackupPreflightResult.Compatible)
    }

    @Test
    fun restoreArchivePreflightRejectsPackageMismatch() {
        val result = RootBackupRestorePreflight.checkArchive(
            manifest = dataManifest(),
            expectedPackageName = "com.other.app",
            requestedCategories = setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA),
            targetUserId = 0,
        )
        assertTrue(result is RootBackupPreflightResult.Rejected)
    }

    @Test
    fun restoreArchivePreflightRequiresDataTarForDataCategories() {
        val manifest = RootBackupManifest(
            createdAtEpochMillis = 1,
            app = identity("a".repeat(64)),
            selection = RootBackupSelection(setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA)),
            containers = listOf(
                RootBackupContainerArtifact(
                    archivePath = "apks.zip",
                    sizeBytes = 10,
                    sha256 = "d".repeat(64),
                    contentType = "application/zip",
                )
            ),
        )
        val result = RootBackupRestorePreflight.checkArchive(
            manifest = manifest,
            expectedPackageName = "com.example.app",
            requestedCategories = setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA),
            targetUserId = 0,
        )
        assertTrue(result is RootBackupPreflightResult.Rejected)
    }

    @Test
    fun restoreArchivePreflightRequiresApkZipForApkCategory() {
        val manifest = RootBackupManifest(
            createdAtEpochMillis = 1,
            app = identity("a".repeat(64)),
            selection = RootBackupSelection(setOf(RootBackupCategory.APK)),
            apks = listOf(
                RootBackupApkArtifact(
                    splitName = null,
                    archivePath = "apks/base.apk",
                    sha256 = "a".repeat(64),
                    containerPath = "apks.zip",
                )
            ),
            containers = listOf(
                RootBackupContainerArtifact(
                    archivePath = "data.tar",
                    sizeBytes = 10,
                    sha256 = "d".repeat(64),
                    contentType = "application/x-tar",
                )
            ),
        )
        val result = RootBackupRestorePreflight.checkArchive(
            manifest = manifest,
            expectedPackageName = "com.example.app",
            requestedCategories = setOf(RootBackupCategory.APK),
            targetUserId = 0,
        )
        assertTrue(result is RootBackupPreflightResult.Rejected)
    }

    private fun dataManifest() = RootBackupManifest(
        createdAtEpochMillis = 1,
        app = identity("a".repeat(64)),
        selection = RootBackupSelection(setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA)),
        entries = listOf(
            RootBackupEntry(
                category = RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                relativePath = "files/prefs.xml",
                archivePath = "data/ce/files/prefs.xml",
                sizeBytes = 1,
                sha256 = "b".repeat(64),
                containerPath = "data.tar",
            )
        ),
        containers = listOf(
            RootBackupContainerArtifact(
                archivePath = "data.tar",
                sizeBytes = 1024,
                sha256 = "c".repeat(64),
                contentType = "application/x-tar",
            )
        ),
    )

    private fun identity(signer: String) = RootBackupAppIdentity(
        packageName = "com.example.app",
        userId = 0,
        uid = 10123,
        versionCode = 42,
        signingCertificateSha256 = signer,
    )
}
