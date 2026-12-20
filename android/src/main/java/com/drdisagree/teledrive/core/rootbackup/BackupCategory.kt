package com.drdisagree.teledrive.core.rootbackup

/**
 * Independently selectable data groups for an application-level backup.
 *
 * These categories describe the archive contract; a category is only marked
 * successful after the privileged source has been read and verified.
 */
enum class BackupCategory {
    APK,
    CREDENTIAL_ENCRYPTED_DATA,
    DEVICE_ENCRYPTED_DATA,
    EXTERNAL_DATA,
    OBB,
    MEDIA,
    PACKAGE_METADATA,
    RUNTIME_PERMISSIONS,
    APP_OPS
}

data class AppBackupSelection(
    val categories: Set<BackupCategory> = BackupCategory.entries.toSet()
) {
    init {
        require(categories.isNotEmpty()) { "At least one backup category must be selected." }
    }

    fun includes(category: BackupCategory): Boolean = category in categories
}
