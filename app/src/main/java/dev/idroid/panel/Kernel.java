package dev.idroid.panel;

import com.ortui.R;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first. Its
 * processes are children of the app's process and share its identity and sandbox. So is
 * the GPU's host (Gpu), started before them where the device has a GPU for it.
 */
final class Kernel {
    private static final String TAG = "iDroid";
    private static final AtomicBoolean gpuWatch = new AtomicBoolean();
    private static Process process;  // the first ikernel process (launchd), if this app process started it

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    private Kernel() { }

    static File home(Context c) {
        return c.getFilesDir();
    }

    /** Is the firmware's root file system in place (scripts/demo.sh puts it there)? */
    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    /** Boots iOS unless it is running already (from this or an earlier app process). */
    static synchronized State boot(Context c) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        if (process != null && process.isAlive()) return State.RUNNING;
        if (panelAnswers()) return State.RUNNING;
        killAll();  // what is left of a boot that no longer serves the panel
        File home = home(c);
        HomeReady.forget(c);  // the new system says again when its Home Screen is up
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        GuestFiles.install(c, new File(home, "root"));  // the speaker's driver, the app installer
        // The guest shares this process's network namespace; what it does not have is the
        // host's resolver. Writing it before launchd starts is what lets the first network
        // request out of iOS resolve at all.
        try {
            com.ortui.data.GuestNetwork.INSTANCE.apply(c, new File(home, "root"));
        } catch (Throwable t) {
            Log.w(TAG, "cannot write the guest resolver", t);
        }
        // configd only accepts a network service it can find in SystemConfiguration, and the
        // guest has no interface of its own — so the service is the loopback proxy. Written
        // before launchd reads the preferences, which is why it lives here and not in the UI.
        try {
            int proxyPort = com.ortui.data.GuestProxy.INSTANCE.start();
            if (proxyPort > 0) {
                com.ortui.data.IosNetwork.INSTANCE.applyProxy(c, new File(home, "root"), proxyPort);
            }
        } catch (Throwable t) {
            Log.w(TAG, "cannot give the guest a network service", t);
        }
        java.util.List<String> gpuArgs = Gpu.start(c, home);  // hardware rendering, where the GPU's host starts
        cmd.addAll(gpuArgs);
        if (gpuArgs.isEmpty()) {
            // No GPU host: frames travel the panel link as full-panel copies, so the panel is
            // held at the CPU path's rate. Gpu owns the number so both paths agree.
            cmd.add("--refresh");
            cmd.add(String.valueOf(Gpu.refreshHz(c)));
        }
        cmd.addAll(lines(new File(home, "ikernel.args")));
        java.util.List<String> program = lines(new File(home, "ikernel.run"));
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        try {
            process = new ProcessBuilder(cmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "ikernel.log"))
                    .start();
            Log.i(TAG, "booted: " + ikernel);
            if (!gpuArgs.isEmpty()) watchGpu(c, home);
            return State.RUNNING;
        } catch (IOException e) {
            Log.e(TAG, "cannot start ikernel", e);
            return State.FAILED;
        }
    }

    /**
     * For debugging, two files beside the root, absent normally, one argument per line:
     * ikernel.args, options for ikernel (tracing and the like), and ikernel.run, a guest
     * program and its arguments to run instead of launchd (a test, in the app's sandbox).
     * (A third, gpu-host.args, is the GPU's host's: Gpu.)
     */
    static java.util.List<String> lines(File f) {
        java.util.List<String> args = new java.util.ArrayList<>();
        if (!f.exists()) return args;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    /**
     * If the GPU host dies on a Vulkan feature it does not have (the attachment feedback loop
     * of Core Animation's precompiled pipelines, or a device-lost), the guest often aborts
     * backboardd and never writes home-ready. Wait for that, then boot once more with `no-gpu`
     * (the CPU path) instead of leaving a black panel. A normal slow first boot has no such
     * log line and is left alone.
     */
    private static void watchGpu(Context c, File home) {
        if (!gpuWatch.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                for (int i = 0; i < 40; ++i) {
                    Thread.sleep(2000);
                    if (new File(home, "root/private/var/idroid/home-ready").exists()) return;
                    if (gpuFatal(home)) break;
                }
                if (new File(home, "root/private/var/idroid/home-ready").exists()) return;
                if (!gpuFatal(home)) return;
                Log.w(TAG, "GPU path aborted (Vulkan feedback loop/device lost): falling back to CPU");
                try { new File(home, "no-gpu").createNewFile(); } catch (IOException ignored) { }
                shutdown();
                boot(c);
            } catch (InterruptedException ignored) {
            } finally {
                gpuWatch.set(false);
            }
        }, "gpu-watch").start();
    }

    private static boolean gpuFatal(File home) {
        return logSays(new File(home, "gpu-host.log"), "VK_ERROR")
                || logSays(new File(home, "gpu-host.log"), "attachment feedback")
                || logSays(new File(home, "gpu-host.log"), "feedback loop")
                || logSays(new File(home, "ikernel.log"), "attachment feedback")
                || logSays(new File(home, "ikernel.log"), "VK_ERROR_DEVICE_LOST")
                || logSays(new File(home, "ikernel.log"), "backboardd") && logSays(new File(home, "ikernel.log"), "abort");
    }

    private static boolean logSays(File log, String what) {
        try (java.io.RandomAccessFile r = new java.io.RandomAccessFile(log, "r")) {
            byte[] b = new byte[(int) Math.min(r.length(), 256 * 1024)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;
        }
    }

    /** Powers the phone off: ends every guest process. */
    static synchronized void shutdown() {
        killAll();
        process = null;
    }

    private static boolean panelAnswers() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", PanelLink.PORT), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Every guest process is an ikernel process of this app (others are not visible in
     * /proc); the GPU's host and its helpers go with them.
     */
    private static void killAll() {
        com.ortui.data.GuestProxy.INSTANCE.stop();  // the port dies with the boot it served
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                String exe = Os.readlink("/proc/" + pid + "/exe");
                boolean ours = exe.endsWith("/libikernel.so");
                for (String program : Gpu.PROGRAMS) ours |= exe.endsWith("/" + program);
                if (ours) android.os.Process.killProcess(pid);
            } catch (ErrnoException x) {
                // not ours, or gone
            }
        }
    }
}
