package com.drdisagree.teledrive.core.rootbackup

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.topjohnwu.superuser.ipc.RootService
import java.io.File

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
            require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
            require(userId >= 0) { "Android user ID cannot be negative." }
            check(Process.myUid() == Process.ROOT_UID) { "Root privileges are not active." }

            return buildList {
                val external = "/storage/emulated/$userId/Android"
                val candidates = listOf(
                    "/data/user/$userId/$packageName",
                    "/data/user_de/$userId/$packageName",
                    "$external/data/$packageName",
                    "$external/obb/$packageName",
                    "$external/media/$packageName",
                )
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

    private companion object {
        val PACKAGE_NAME = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
    }
}
