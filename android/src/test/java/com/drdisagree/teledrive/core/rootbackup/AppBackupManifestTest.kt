package com.drdisagree.teledrive.core.rootbackup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBackupManifestTest {
    @Test
    fun defaultSelectionIncludesEverySupportedCategory() {
        assertEquals(BackupCategory.entries.toSet(), AppBackupSelection().categories)
    }

    @Test
    fun manifestEntryAcceptsSafeRelativeArchivePath() {
        val entry = BackupManifestEntry(
            category = BackupCategory.APK,
            archivePath = "apps/com.example.app/base.apk",
            status = EntryStatus.INCLUDED
        )
        assertEquals(EntryStatus.INCLUDED, entry.status)
    }

    @Test
    fun manifestEntryRejectsParentTraversal() {
        val failure = runCatching {
            BackupManifestEntry(
                category = BackupCategory.APK,
                archivePath = "apps/com.example.app/../../private",
                status = EntryStatus.INCLUDED
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun manifestEntryRejectsAbsolutePaths() {
        val failure = runCatching {
            BackupManifestEntry(
                category = BackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                archivePath = "/data/user/0/com.example.app",
                status = EntryStatus.INCLUDED
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun nonIncludedEntriesRequireAnExplicitReason() {
        val failure = runCatching {
            BackupManifestEntry(
                category = BackupCategory.OBB,
                archivePath = null,
                status = EntryStatus.UNAVAILABLE
            )
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }
}
