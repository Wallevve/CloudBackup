package com.drdisagree.teledrive.core.rootbackup

import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupManifest
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection
import java.io.InputStream
import java.io.OutputStream

/**
 * Privileged engine boundary. Implementations must run only after explicit
 * root authorization and must never expose arbitrary shell execution to UI.
 *
 * The engine deals in streams so TeleDrive's storage/transfer layer can own
 * archive persistence, upload, download, and retry behavior.
 */
interface RootBackupEngine {
    suspend fun backupApp(
        packageName: String,
        userId: Int,
        selection: RootBackupSelection,
        destination: OutputStream,
        onProgress: (BackupProgress) -> Unit
    ): RootBackupManifest

    suspend fun restoreApp(
        source: InputStream,
        expectedPackageName: String,
        targetUserId: Int,
        options: RestoreOptions,
        onProgress: (RestoreProgress) -> Unit
    ): RestoreResult

    suspend fun checkRootAccess(): RootAccessState
}

data class BackupProgress(
    val packageName: String,
    val category: RootBackupCategory?,
    val completedBytes: Long,
    val totalBytes: Long?
) {
    init {
        require(completedBytes >= 0)
        require(totalBytes == null || totalBytes >= 0)
    }
}

data class RestoreProgress(
    val packageName: String,
    val stage: RestoreStage,
    val completedBytes: Long,
    val totalBytes: Long?
) {
    init {
        require(completedBytes >= 0)
        require(totalBytes == null || totalBytes >= 0)
    }
}

enum class RestoreStage {
    PREFLIGHT,
    VERIFY_ARCHIVE,
    VERIFY_PACKAGE_IDENTITY,
    CREATE_SAFETY_SNAPSHOT,
    INSTALL_APK,
    STOP_APP,
    RESTORE_CE_DATA,
    RESTORE_DE_DATA,
    RESTORE_EXTERNAL_DATA,
    RESTORE_OBB,
    RESTORE_MEDIA,
    REPAIR_METADATA,
    VERIFY_RESULT,
    COMPLETE
}

data class RestoreOptions(
    val restoreCategories: Set<RootBackupCategory>,
    /** Destructive restore must be preceded by a verified safety snapshot. */
    val requireSafetySnapshot: Boolean = true,
    val allowVersionMismatch: Boolean = false
) {
    init {
        require(restoreCategories.isNotEmpty())
    }
}

data class RestoreResult(
    val packageName: String,
    val restored: Set<RootBackupCategory>,
    val skipped: Map<RootBackupCategory, String>,
    val failed: Map<RootBackupCategory, String>,
    val rolledBack: Boolean
) {
    val isSuccessful: Boolean
        get() = failed.isEmpty() && skipped.isEmpty()
}

sealed interface RootAccessState {
    data object Available : RootAccessState
    data object NotInstalled : RootAccessState
    data object PermissionDenied : RootAccessState
    data class Error(val message: String) : RootAccessState
}
