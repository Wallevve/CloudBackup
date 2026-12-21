package com.drdisagree.teledrive.core.rootbackup;

interface IRootBackupService {
    boolean isRootProcess();
    int getEffectiveUid();
    List<String> getAvailableAppDataRoots(String packageName, int userId);
}
