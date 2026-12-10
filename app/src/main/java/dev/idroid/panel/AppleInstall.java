package dev.idroid.panel;

import android.content.Context;

import java.io.File;

/**
 * Installs a firmware whose members are not the built-in iPhone14,7 ones — an iPadOS IPSW
 * whose images are already unpacked into a directory — through the same fwprep the app
 * ships. The device tree of that board is what builds the IOKit registry, so a firmware
 * without one is refused instead of being installed half-way.
 */
public final class AppleInstall {
    private AppleInstall() { }

    public static final class Outcome {
        public final boolean ok;
        public final String message;

        Outcome(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    public static Outcome install(
            Context c,
            File firmwareDir,
            String system,
            String cryptex,
            String deviceTree,
            boolean noCryptex
    ) {
        if (firmwareDir == null || !firmwareDir.isDirectory())
            return new Outcome(false, "固件目录不存在");
        if (system == null || !new File(firmwareDir, system).isFile())
            return new Outcome(false, "缺少系统卷镜像（System .dmg.aea）");
        if (deviceTree == null || !new File(firmwareDir, deviceTree).isFile())
            return new Outcome(false, "缺少该机型的 DeviceTree（.im4p），无法生成 IOKit 注册表");
        if (!noCryptex && (cryptex == null || !new File(firmwareDir, cryptex).isFile()))
            return new Outcome(false, "缺少 OS cryptex 镜像；若该固件没有 cryptex，请显式选择无 cryptex");

        FirmwareInstall install = new FirmwareInstall(c);
        boolean ok = install.run(
                new FirmwareInstall.Spec(system, cryptex, deviceTree, noCryptex),
                firmwareDir
        );
        if (ok) return new Outcome(true, "固件已安装到 iDroid 根目录");
        String why = FirmwareInstall.status.error;
        return new Outcome(false, why == null ? "fwprep 安装失败（见 fwprep.log）" : why);
    }

    public static int step() {
        return FirmwareInstall.status.step;
    }

    public static String stepName() {
        return FirmwareInstall.stepName();
    }
}
