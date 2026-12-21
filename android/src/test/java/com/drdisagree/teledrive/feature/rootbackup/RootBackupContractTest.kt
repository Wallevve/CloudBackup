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

    private fun identity(signer: String) = RootBackupAppIdentity(
        packageName = "com.example.app",
        userId = 0,
        uid = 10123,
        versionCode = 42,
        signingCertificateSha256 = signer,
    )
}
