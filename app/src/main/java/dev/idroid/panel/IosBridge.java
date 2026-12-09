package dev.idroid.panel;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import java.io.File;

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
        return (int) (android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) / 1024);
    }

    // ---- render mode / display repair (new UI) ----

    /** GPU is the default; `no-gpu` beside the root forces Core Animation onto the CPU. */
    public static boolean gpuEnabled(Context c) {
        return !new File(Kernel.home(c), "no-gpu").exists();
    }

    public static void setGpuEnabled(Context c, boolean enabled) {
        File flag = new File(Kernel.home(c), "no-gpu");
        try {
            if (enabled) flag.delete();
            else if (!flag.exists()) flag.createNewFile();
        } catch (java.io.IOException ignored) { }
    }

    /** Delete icon caches that survive a normal reboot; SpringBoard recreates them. */
    public static int clearIconCache(Context c) {
        File root = new File(Kernel.home(c), "root/private/var/mobile/Library/Caches");
        String[] names = {
                "com.apple.IconsCache",
                "com.apple.IconServices",
                "com.apple.MobileIcons",
                "com.apple.SpringBoard"
        };
        int cleared = 0;
        for (String name : names) {
            File dir = new File(root, name);
            if (delete(dir)) cleared++;
        }
        return cleared;
    }

    private static boolean delete(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        return f.delete();
    }

    /** Stops the guest and opens the panel again, which starts it with the current flags. */
    public static void restart(Context c) {
        Kernel.shutdown();
        Intent intent = new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        c.startActivity(intent);
    }
}
