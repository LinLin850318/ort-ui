package dev.idroid.panel;

import android.content.Context;
import android.content.Intent;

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
        Setup.CpuCheck check = Setup.checkCpu();
        return check == null ? null : check.missingRequired;
    }

    /** Where iDroid keeps its root, firmware and staging: the one place storage is spent. */
    public static java.io.File home(Context c) {
        return Kernel.home(c);
    }

    public static long storageNeeded(Context c) {
        return Setup.storageNeededWhole(c);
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
        // The old snapshots were drawn by the other pipeline; left in place they would be
        // reused and the screen would look unchanged after the switch.
        clearIconCache(c);
    }

    /** How often iOS is asked to draw a second on the route the engine took. */
    public static int refreshHz(Context c) {
        return Math.round(Gpu.allowedRate(c, false));
    }

    /** Writes the rate the Apple page asked for; the next boot reads it. */
    public static void setRefreshHz(Context c, int hz) {
        int clamped = Math.max(30, Math.min(hz, 120));
        File flag = new File(Kernel.home(c), "gpu.refresh");
        try {
            if (clamped == 60) flag.delete();  // 60 is what the GPU path uses by default
            else java.nio.file.Files.write(flag.toPath(),
                    (clamped + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        } catch (Exception ignored) { }
    }

    /** Full image decoding: what makes Assets.car icons draw instead of grey squares. */
    public static boolean imagesFullEnabled(Context c) {
        return !new File(Kernel.home(c), "images-compat").exists();
    }

    public static void setImagesFull(Context c, boolean full) {
        File flag = new File(Kernel.home(c), "images-compat");
        try {
            if (full) flag.delete();
            else if (!flag.exists()) flag.createNewFile();
        } catch (java.io.IOException ignored) { }
        clearIconCache(c);
    }

    /**
     * Delete the caches SpringBoard draws its icons from. A grey rounded square is not a
     * missing icon image: it is the placeholder SpringBoard shows while its snapshot database
     * has no entry, which happens when the snapshot services could not render (no GPU) and
     * never retried. Removing the snapshots, the splash images of the apps and the widget
     * caches makes SpringBoard rebuild them on the next run.
     */
    public static int clearIconCache(Context c) {
        File caches = new File(Kernel.home(c), "root/private/var/mobile/Library/Caches");
        File mobile = new File(Kernel.home(c), "root/private/var/mobile/Library");
        String[] cacheNames = {
                "com.apple.IconsCache",
                "com.apple.IconServices",
                "com.apple.MobileIcons",
                "com.apple.SpringBoard",
                "Icons",
                "com.apple.SplashBoard",
                "Snapshots"
        };
        int cleared = 0;
        for (String name : cacheNames) {
            if (delete(new File(caches, name))) cleared++;
        }
        String[] stateNames = {
                "SplashBoard/Snapshots",
                "SpringBoard/IconState.plist",
                "SpringBoard/WidgetLayout.plist",
                "Widgets"
        };
        for (String name : stateNames) {
            if (delete(new File(mobile, name))) cleared++;
        }
        return cleared;
    }

    /** What the icon repair did, for the page to show instead of a silent success. */
    public static String iconRepairReport(Context c) {
        int cleared = clearIconCache(c);
        boolean gpu = gpuEnabled(c);
        return "已清理 " + cleared + " 处快照缓存；渲染：" + (gpu ? "GPU" : "CPU 兼容")
                + "，图像解码：" + (imagesFullEnabled(c) ? "完整" : "兼容")
                + "。重启后 SpringBoard 会重建图标快照"
                + (gpu ? "。" : "；CPU 模式下部分图标仍可能保留占位，切回 GPU 可恢复。");
    }

    private static boolean delete(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        return f.delete();
    }

    /** Which device's firmware the runtime is set to boot (iPhone, iPad, Watch, Mac). */
    public static String deviceName(Context c) {
        Device device = device(c);
        return device == null ? "" : device.name + " · " + device.system + " " + device.version;
    }

    private static Device device(Context c) {
        try {
            return Device.current(c);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Stops the guest and opens the panel again, which starts it with the current flags. */
    public static void restart(Context c) {
        Kernel.shutdown();
        Intent intent = new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        c.startActivity(intent);
    }
}