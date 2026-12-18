package dev.idroid.panel;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Installs a firmware whose members are already unpacked into a directory — an IPSW the user
 * brought, or the members the firmware page downloaded — through the same fwprep the app
 * ships. fwprep looks the members up by the names the device's restore archive gives them, so
 * the files are staged under those names first; a member the runtime does not use is refused
 * instead of installed half-way.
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

        Device device = Device.current(c);
        if (device == null)
            return new Outcome(false, "没有选定的设备，无法确定 fwprep 的 -device");

        // The runtime's fwprep builds the IOKit registry from one of a fixed set of trees; a
        // firmware whose tree it does not know would fail inside fwprep with a message the user
        // cannot act on, so it is refused here with the reason.
        String expectedTree = device.deviceTree();
        if (!expectedTree.equalsIgnoreCase(new File(deviceTree).getName()))
            return new Outcome(false, "该机型固件暂不受运行时支持：fwprep 只认 "
                    + expectedTree + " 这棵树，当前固件是 " + new File(deviceTree).getName()
                    + "（可在设置里切换设备）");

        // fwprep finds each member by the name its restore archive carries, so the staged copy
        // must carry that name and not the one the directory happens to use.
        String[] members = device.members;
        File staging = FirmwareDownload.dir(c);
        if (!staging.exists() && !staging.mkdirs())
            return new Outcome(false, "无法创建固件暂存目录 " + staging.getPath());
        try {
            copy(new File(firmwareDir, deviceTree), FirmwareDownload.file(c, members[0]));
            copy(new File(firmwareDir, system), FirmwareDownload.file(c, members[1]));
            if (!noCryptex) copy(new File(firmwareDir, cryptex), FirmwareDownload.file(c, members[2]));
        } catch (IOException e) {
            return new Outcome(false, "暂存固件失败：" + e.getMessage());
        }

        FirmwareInstall install = new FirmwareInstall(c);
        boolean ok = install.run();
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

    private static void copy(File from, File to) throws IOException {
        if (from.getAbsolutePath().equals(to.getAbsolutePath())) return;
        File parent = to.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs())
            throw new IOException("无法创建 " + parent.getPath());
        try (InputStream in = new FileInputStream(from);
             OutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[1 << 20];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        }
    }
}