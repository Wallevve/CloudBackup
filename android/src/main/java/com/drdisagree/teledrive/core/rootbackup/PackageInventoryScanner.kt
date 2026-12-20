package com.drdisagree.teledrive.core.rootbackup

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * Non-privileged package metadata discovery.
 *
 * This scanner does not claim to enumerate hidden/system packages. Complete
 * inventory will be supplied by the privileged root-service adapter once the
 * upstream AIDL/native engine is ported.
 */
class PackageInventoryScanner(context: Context) {
    private val packageManager = context.applicationContext.packageManager

    @Suppress("DEPRECATION")
    fun inspect(packageName: String): PackageInventoryItem {
        require(PACKAGE_NAME_PATTERN.matches(packageName)) { "Invalid package name." }

        val signingFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val flags = PackageManager.GET_META_DATA or signingFlag
        val packageInfo = packageManager.getPackageInfo(packageName, flags)
        val applicationInfo = requireNotNull(packageInfo.applicationInfo) {
            "Package has no ApplicationInfo: $packageName"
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
                @Suppress("DEPRECATION")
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
