package dev.idroid.panel;

import android.content.Context;
import android.system.Os;
import android.system.OsConstants;

/** Small public facade so the host UI can show iDroid state without reflection. */
public final class IosBridge {
    private IosBridge() { }

    public static boolean firmwareInstalled(Context c) {
        return Kernel.hasFirmware(c);
    }

    public static boolean needsSetup(Context c) {
        return Setup.needed(c);
    }

    /** null when every CPU feature is present; "" when not arm64; else missing list. */
    public static String missingCpuFeatures() {
        return Setup.missingCpuFeatures();
    }

    public static long storageNeeded() {
        return Setup.STORAGE_NEEDED;
    }

    public static boolean firstBoot(Context c) {
        return Setup.firstBoot(c);
    }

    public static int pageSizeKb() {
        return (int) (Os.sysconf(OsConstants._SC_PAGESIZE) / 1024);
    }
}
