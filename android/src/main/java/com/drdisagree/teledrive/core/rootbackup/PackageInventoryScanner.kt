package com.drdisagree.teledrive.core.rootbackup

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * Non-privileged package metadata discovery.
 *
 * QUERY_ALL_PACKAGES allows a sideloaded backup manager to inventory installed apps.
 * Actual APK bytes are read only by RootBackupRootService after root authorization.
 */
class PackageInventoryScanner(context: Context) {
    private val packageManager = context.applicationContext.packageManager

    @Suppress("DEPRECATION")
    fun inspect(packageName: String): PackageInventoryItem {
        require(PACKAGE_NAME_PATTERN.matches(packageName)) { "Invalid package name." }
        return toInventoryItem(packageManager.getPackageInfo(packageName, packageInfoFlags()))
    }

    /** Returns every package visible to this app, sorted by package name. */
    @Suppress("DEPRECATION")
    fun scanInstalledPackages(): List<PackageInventoryItem> =
        packageManager.getInstalledPackages(packageInfoFlags())
            .map(::toInventoryItem)
            .sortedBy(PackageInventoryItem::packageName)

    @Suppress("DEPRECATION")
    private fun packageInfoFlags(): Int {
        val signingFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        return PackageManager.GET_META_DATA or signingFlag
    }

    @Suppress("DEPRECATION")
    private fun toInventoryItem(packageInfo: PackageInfo): PackageInventoryItem {
        val applicationInfo = requireNotNull(packageInfo.applicationInfo) {
            "Package has no ApplicationInfo: ${packageInfo.packageName}"
        }

        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.signingInfo?.apkContentsSigners.orEmpty().map { it.toByteArray() }
        } else {
            packageInfo.signatures.orEmpty().map { it.toByteArray() }
        }

        return PackageInventoryItem(
            packageName = packageInfo.packageName,
            versionName = packageInfo.versionName,
            versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.longVersionCode
            } else {
                packageInfo.versionCode.toLong()
            },
            targetSdk = applicationInfo.targetSdkVersion,
            uid = applicationInfo.uid,
            baseApkPath = applicationInfo.sourceDir,
            splitApkPaths = applicationInfo.splitSourceDirs?.toList().orEmpty(),
            signingCertificateSha256 = signatures.map(::sha256).sorted()
        )
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    companion object {
        private val PACKAGE_NAME_PATTERN =
            Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
    }
}

data class PackageInventoryItem(
    val packageName: String,
    val versionName: String?,
    val versionCode: Long,
    val targetSdk: Int,
    val uid: Int,
    val baseApkPath: String,
    val splitApkPaths: List<String>,
    val signingCertificateSha256: List<String>
)
