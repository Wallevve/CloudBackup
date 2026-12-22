package com.drdisagree.teledrive.core.rootbackup;

import android.os.ParcelFileDescriptor;

interface IRootBackupService {
    boolean isRootProcess();
    int getEffectiveUid();
    List<String> getAvailableAppDataRoots(String packageName, int userId);

    /**
     * Streams the PackageManager-resolved base APK and split APKs as a ZIP archive.
     * The caller supplies only a package name and an output pipe, never source paths.
     * Returns the total number of source APK bytes copied.
     */
    String writePackageApkArchive(String packageName, in ParcelFileDescriptor destination);
    String writePackageDataArchive(String packageName, int userId, in String[] categories, in ParcelFileDescriptor destination);
}
