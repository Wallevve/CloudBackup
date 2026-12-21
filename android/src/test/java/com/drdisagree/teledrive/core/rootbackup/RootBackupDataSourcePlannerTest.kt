package com.drdisagree.teledrive.core.rootbackup

import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootBackupDataSourcePlannerTest {
    @Test
    fun plansAllSelectedDataRootsIndependently() {
        val plan = RootBackupDataSourcePlanner.plan(
            packageName = "com.example.app",
            userId = 10,
            selection = RootBackupSelection(
                setOf(
                    RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA,
                    RootBackupCategory.DEVICE_ENCRYPTED_DATA,
                    RootBackupCategory.EXTERNAL_DATA,
                    RootBackupCategory.OBB,
                    RootBackupCategory.MEDIA,
                )
            ),
        )

        assertEquals(5, plan.sources.size)
        assertEquals(
            setOf(
                "/data/user/10/com.example.app",
                "/data/user_de/10/com.example.app",
                "/storage/emulated/10/Android/data/com.example.app",
                "/storage/emulated/10/Android/obb/com.example.app",
                "/storage/emulated/10/Android/media/com.example.app",
            ),
            plan.sources.map { it.devicePath }.toSet(),
        )
        assertEquals(
            setOf(RootBackupCategory.CREDENTIAL_ENCRYPTED_DATA),
            plan.sources.filter { it.required }.map { it.category }.toSet(),
        )
    }

    @Test
    fun apkIsNotTreatedAsAnAppDataDirectory() {
        val plan = RootBackupDataSourcePlanner.plan(
            packageName = "com.example.app",
            userId = 0,
            selection = RootBackupSelection(setOf(RootBackupCategory.APK)),
        )

        assertTrue(plan.sources.isEmpty())
        assertTrue(plan.unsupported.isEmpty())
    }

    @Test
    fun runtimeStateIsExplicitlyReportedAsUnsupported() {
        val plan = RootBackupDataSourcePlanner.plan(
            packageName = "com.example.app",
            userId = 0,
            selection = RootBackupSelection(setOf(RootBackupCategory.RUNTIME_STATE)),
        )

        assertTrue(plan.sources.isEmpty())
        assertTrue(plan.unsupported.containsKey(RootBackupCategory.RUNTIME_STATE))
        assertFalse(plan.unsupported[RootBackupCategory.RUNTIME_STATE].isNullOrBlank())
    }

    @Test
    fun rejectsUnsafePackageAndUserThroughSharedPathResolver() {
        assertTrue(
            runCatching {
                RootBackupDataSourcePlanner.plan(
                    "../bad",
                    0,
                    RootBackupSelection(setOf(RootBackupCategory.EXTERNAL_DATA)),
                )
            }.isFailure
        )
        assertTrue(
            runCatching {
                RootBackupDataSourcePlanner.plan(
                    "com.example.app",
                    -1,
                    RootBackupSelection(setOf(RootBackupCategory.EXTERNAL_DATA)),
                )
            }.isFailure
        )
    }
}
