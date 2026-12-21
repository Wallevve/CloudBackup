package com.drdisagree.teledrive.core.rootbackup

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.drdisagree.teledrive.feature.rootbackup.RootBackupCategory
import com.drdisagree.teledrive.feature.rootbackup.RootBackupPathResolver
import com.topjohnwu.superuser.ipc.RootService

/**
 * Small, allow-listed root IPC surface.
 *
 * It intentionally exposes no arbitrary shell, arbitrary file path, delete, or write method.
 * Actual archive streaming will be added behind this boundary after the upstream native and
 * restore components have been ported and audited.
 */
class RootBackupRootService : RootService() {
    override fun onBind(intent: Intent): IBinder = object : IRootBackupService.Stub() {
        override fun isRootProcess(): Boolean {
            enforceAppCaller()
            return Process.myUid() == Process.ROOT_UID
        }

        override fun getEffectiveUid(): Int {
            enforceAppCaller()
            return Process.myUid()
        }

        override fun getAvailableAppDataRoots(packageName: String, userId: Int): MutableList<String> {
            enforceAppCaller()
            check(Process.myUid() == Process.ROOT_UID) { "Root privileges are not active." }

            return buildList {
                val candidates = RootBackupCategory.values().mapNotNull { category ->
                    RootBackupPathResolver.deviceRoot(category, packageName, userId)
                }
                candidates.forEach { path ->
                    if (isExistingDirectory(path)) add(path)
                }
            }.toMutableList()
        }

        private fun enforceAppCaller() {
            val expectedUid = applicationInfo.uid
            check(Binder.getCallingUid() == expectedUid) {
                "Caller is not the owning application UID."
            }
        }

        private fun isExistingDirectory(path: String): Boolean = runCatching {
            val stat = Os.lstat(path)
            OsConstants.S_ISDIR(stat.st_mode)
        }.getOrDefault(false)
    }

}
