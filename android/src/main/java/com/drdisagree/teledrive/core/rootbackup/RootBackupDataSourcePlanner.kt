package com.drdisagree.teledrive.core.rootbackup

import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupPathResolver
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection

/**
 * Produces an allow-listed, deterministic plan for app-data roots.
 *
 * This is deliberately a planning layer only: the root service must still lstat each
 * source, reject symlink roots, and stream the contents with metadata-preserving TAR.
 */
object RootBackupDataSourcePlanner {
    fun plan(
        packageName: String,
        userId: Int,
        selection: RootBackupSelection,
    ): DataSourcePlan {
        val requested = selection.categories
        val supportedDataCategories = setOf(
            RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
            RootBackupCategory.DEVICE_ENCRYPTED_DATA,
            RootBackupCategory.EXTERNAL_DATA,
            RootBackupCategory.OBB,
            RootBackupCategory.MEDIA,
        )

        val sources = supportedDataCategories
            .filter { it in requested }
            .mapNotNull { category ->
                RootBackupPathResolver.deviceRoot(category, packageName, userId)
                    ?.let { DataSourceCandidate(category, it, required = category == RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA) }
            }
            .sortedBy { it.category.ordinal }

        val unsupported = requested
            .filter { it == RootBackupCategory.RUNTIME_STATE }
            .associateWith { "Runtime permissions and app-ops export is not implemented yet." }

        return DataSourcePlan(
            packageName = packageName,
            userId = userId,
            sources = sources,
            unsupported = unsupported,
        )
    }
}

data class DataSourceCandidate(
    val category: RootBackupCategory,
    /** Device path is passed only to the privileged root service, never stored in archive metadata. */
    val devicePath: String,
    /** CE is mandatory when explicitly selected; missing CE must fail the backup. */
    val required: Boolean,
)

data class DataSourcePlan(
    val packageName: String,
    val userId: Int,
    val sources: List<DataSourceCandidate>,
    val unsupported: Map<RootBackupCategory, String>,
)
