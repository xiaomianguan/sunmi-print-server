package cc.wuersan008.smprintserver;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Optional root integration. The app is fully functional without root; when the user enables
 * root features we look for root and use a small helper to auto-confirm SSP pairing requests
 * (and to keep the adapter discoverable as a fallback for ROMs that block the hidden API).
 *
 * Two routes are supported:
 *  1. Generic rooted devices (Magisk / SuperSU / the P1 root manager's su when executable):
 *     run RootHelper via app_process under su.
 *  2. This P1's built-in root daemon (127.0.0.1:34567): deploy libsmprintroot.so via toybox,
 *     launch it with LD_PRELOAD; it forks a daemon (127.0.0.1:34570) that talks to
 *     bluetooth_manager / IBluetooth through raw Binder calls.
 */
public final class RootFeatures {

    public interface Listener {
        void onRootStatusChanged(boolean available, boolean helperReady,
                                 int messageRes, Object... messageArgs);
        void onRootLog(String message);
    }

    public interface ConfirmCallback {
        void onResult(boolean confirmed);
    }

    private static final String TAG = "SunmiPrintServer";

    private static final int ROOT_DAEMON_PORT = 34567;
    private static final int P1_DAEMON_PORT = 34570;
    private static final String P1_LIB_REMOTE = "/data/local/libsmprintroot.so";
    private static final String P1_LIB_REMOTE_NEW = "/data/local/libsmprintroot.so.new";
    private static final String P1_PID_FILE = "/data/local/smprintroot.pid";

    private final Context context;
    private final Listener listener;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private volatile String suPath = null;
    private volatile boolean suChecked = false;
    private volatile boolean rootShellOk = false;
    private volatile boolean helperReady = false;
    private volatile boolean p1Mode = false;
    private volatile String p1Token = null;
    private volatile boolean probeRunning = false;
    private volatile boolean released = false;

    public RootFeatures(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isRootShellOk() { return rootShellOk; }
    public boolean isHelperReady() { return helperReady; }
    public boolean isProbeRunning() { return probeRunning; }

    public void probe() {
        if (probeRunning || released) return;
        probeRunning = true;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    doProbe();
                } finally {
                    probeRunning = false;
                }
            }
        });
    }

    private void doProbe() {
        if (released) return;

        // Fast path: P1-style root daemon (works even when app_process is blocked for su).
        if (probeP1Bridge()) {
            rootShellOk = true;
            helperReady = true;
            p1Mode = true;
            notifyStatus(true, true, R.string.root_status_helper_ready_p1);
            return;
        }

        // Generic su route (Magisk, SuperSU, ...).
        if (!suChecked) {
            suChecked = true;
            suPath = findSu();
        }
        if (suPath == null) {
            rootShellOk = false;
            helperReady = false;
            notifyStatus(false, false, R.string.root_status_not_available);
            return;
        }
        String id = runSu("id", 30000);
        if (id == null || !id.contains("uid=0")) {
            rootShellOk = false;
            helperReady = false;
            notifyStatus(false, false, R.string.root_status_access_denied);
            return;
        }
        rootShellOk = true;
        String apk = context.getPackageCodePath();
        String ping = runSu("export CLASSPATH='" + apk + "'; /system/bin/app_process /system/bin "
                + RootHelper.class.getName() + " ping", 20000);
        if (ping != null && ping.contains("ROOTHELPER_OK")) {
            p1Mode = false;
            helperReady = true;
            notifyStatus(true, true, R.string.root_status_helper_ready, firstLine(ping));
        } else {
            p1Mode = false;
            helperReady = false;
            if (ping != null) {
                notifyStatus(true, false, R.string.root_status_helper_blocked_detail, firstLine(ping));
            } else {
                notifyStatus(true, false, R.string.root_status_helper_blocked);
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // P1 root daemon bridge
    // ---------------------------------------------------------------------------------------

    private boolean probeP1Bridge() {
        String id = rootDaemonCommand("toybox id", null, 2500);
        if (id == null || !id.contains("uid=0")) {
            return false;
        }
        if (released) return false;
        byte[] lib;
        try {
            lib = readAsset("libsmprintroot.so");
        } catch (Throwable t) {
            Log.w(TAG, "native helper asset missing", t);
            return false;
        }
        // Deploy library atomically to /data/local.
        rootDaemonCommand("toybox dd of=" + P1_LIB_REMOTE_NEW + " bs=1 count=" + lib.length,
                lib, 8000);
        rootDaemonCommand("toybox chmod 755 " + P1_LIB_REMOTE_NEW, null, 3000);
        rootDaemonCommand("toybox mv -f " + P1_LIB_REMOTE_NEW + " " + P1_LIB_REMOTE, null, 3000);

        // Stop an older instance if present.
        String pidTxt = rootDaemonCommand("toybox cat " + P1_PID_FILE, null, 2500);
        if (pidTxt != null) {
            try {
                int pid = Integer.parseInt(pidTxt.trim());
                if (pid > 1) {
                    String cmdline = rootDaemonCommand("toybox cat /proc/" + pid + "/cmdline", null, 1500);
                    if (cmdline != null && (cmdline.contains("smprintroot") || cmdline.contains("logcat"))) {
                        rootDaemonCommand("toybox kill " + pid, null, 2000);
                        // Give the old instance a moment to release the port.
                        for (int k = 0; k < 12; k++) {
                            if (!daemonPortOpen()) break;
                            try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        String token = randomToken();
        p1Token = token;
        String launch = "toybox env LD_PRELOAD=" + P1_LIB_REMOTE
                + " SMROOT_LAUNCH=1 SMROOT_TOKEN=" + token
                + " SMROOT_PORT=" + P1_DAEMON_PORT
                + " /system/bin/logcat -d -t 1 -s smprintroot";
        rootDaemonCommand(launch, null, 2500);

        for (int i = 0; i < 12; i++) {
            String pong = p1Request("PING", null, 1200);
            if (pong != null && pong.startsWith("OK PONG")) {
                return true;
            }
            try { Thread.sleep(150); } catch (InterruptedException ignored) {}
        }
        p1Token = null;
        return false;
    }

    private boolean daemonPortOpen() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", P1_DAEMON_PORT), 150);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private String rootDaemonCommand(String command, byte[] payload, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", ROOT_DAEMON_PORT), 1500);
            s.setSoTimeout(timeoutMs);
            OutputStream os = s.getOutputStream();
            os.write(command.getBytes("US-ASCII"));
            os.write('\n');
            if (payload != null) os.write(payload);
            os.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 65536) break;
                }
            } catch (SocketTimeoutException ignored) {
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private String p1Request(String cmd, String args, int timeoutMs) {
        String token = p1Token;
        if (token == null) return null;
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress("127.0.0.1", P1_DAEMON_PORT), 1000);
            s.setSoTimeout(timeoutMs);
            String line = cmd + " " + token + (args != null && args.length() > 0 ? " " + args : "") + "\n";
            s.getOutputStream().write(line.getBytes("US-ASCII"));
            s.getOutputStream().flush();
            BufferedReaderReader r = new BufferedReaderReader(s.getInputStream());
            return r.readLine(512);
        } catch (Throwable t) {
            return null;
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    /** One line reader without pulling in BufferedReader's larger buffer. */
    private static final class BufferedReaderReader {
        private final InputStream in;
        BufferedReaderReader(InputStream in) { this.in = in; }
        String readLine(int max) throws Exception {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            while (bos.size() < max) {
                int c = in.read();
                if (c < 0) break;
                if (c == '\n') break;
                if (c != '\r') bos.write(c);
            }
            return new String(bos.toByteArray(), "UTF-8");
        }
    }

    private static String randomToken() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }

    private byte[] readAsset(String name) throws Exception {
        InputStream in = context.getAssets().open(name);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
        }
    }

    // ---------------------------------------------------------------------------------------
    // Actions
    // ---------------------------------------------------------------------------------------

    /** Ask the root helper to make the adapter discoverable indefinitely. */
    public void makeDiscoverable() {
        if (!helperReady) return;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                if (p1Mode) {
                    String out = p1Request("DISC", null, 6000);
                    String detail = out == null
                            ? AppLocale.getString(context, R.string.root_log_no_response)
                            : out.trim();
                    listener.onRootLog(AppLocale.getString(context, R.string.root_log_discoverable, detail));
                } else {
                    String out = runHelper("discoverable", 15000);
                    String detail = out == null
                            ? AppLocale.getString(context, R.string.root_log_failed)
                            : firstLine(out);
                    listener.onRootLog(AppLocale.getString(context, R.string.root_log_discoverable, detail));
                }
            }
        });
    }

    public boolean isP1Bridge() {
        return helperReady && p1Mode;
    }

    /**
     * Confirm an SSP pairing request (variant 2 = numeric comparison, 3 = consent) on the root
     * executor and report whether the Bluetooth stack accepted the confirmation. Runs off the
     * main thread; the P1 daemon call itself is bounded by short socket timeouts.
     */
    public void confirmPairingChecked(final String address, final int variant,
                                      final ConfirmCallback callback) {
        if (!helperReady || address == null || !(variant == 2 || variant == 3)) {
            callback.onResult(false);
            return;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok;
                if (p1Mode) {
                    String out = p1Request("CONFIRM", address + " " + variant, 3000);
                    ok = out != null && out.trim().equals("OK CONFIRM 1");
                    String detail = out == null
                            ? AppLocale.getString(context, R.string.root_log_no_response)
                            : out.trim().replace("OK ", "");
                    listener.onRootLog(AppLocale.getString(context, R.string.root_log_pairing,
                            address, detail));
                } else {
                    String out = runHelper("confirm " + address + " " + variant, 15000);
                    ok = out != null && out.contains("ROOTHELPER_CONFIRM true");
                    String detail = out == null
                            ? AppLocale.getString(context, R.string.root_log_failed)
                            : firstLine(out);
                    listener.onRootLog(AppLocale.getString(context, R.string.root_log_pairing,
                            address, detail));
                }
                callback.onResult(ok);
            }
        });
    }

    public void release() {
        released = true;
        executor.shutdownNow();
    }

    private String runHelper(String args, int timeoutMs) {
        String apk = context.getPackageCodePath();
        String cmd = "export CLASSPATH='" + apk + "'; /system/bin/app_process /system/bin "
                + RootHelper.class.getName() + " " + args;
        return runSu(cmd, timeoutMs);
    }

    private void notifyStatus(boolean root, boolean helper, int msgRes, Object... msgArgs) {
        if (!released) listener.onRootStatusChanged(root, helper, msgRes, msgArgs);
    }

    private String findSu() {
        String[] candidates = {
                "su", "/system/xbin/su", "/system/bin/su", "/sbin/su",
                "/data/local/su", "/data/local/xbin/su", "/data/local/bin/su",
                "/su/bin/su", "/magisk/su"
        };
        for (String c : candidates) {
            if (c.startsWith("/") && !new File(c).exists()) continue;
            String out = runRaw(c, "id", 10000);
            if (out != null && out.contains("uid=0")) {
                return c;
            }
        }
        return null;
    }

    private String runSu(String command, int timeoutMs) {
        String su = suPath;
        if (su == null) return null;
        return runRaw(su, command, timeoutMs);
    }

    private String runRaw(String binary, String command, int timeoutMs) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(binary, "-c", command);
            pb.redirectErrorStream(true);
            p = pb.start();
            try {
                OutputStream os = p.getOutputStream();
                os.close();
            } catch (Throwable ignored) {
            }
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                try { p.destroy(); } catch (Throwable ignored) {}
                return null;
            }
            InputStream in = p.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 8192) break;
            }
            return new String(bos.toByteArray(), "UTF-8").trim();
        } catch (Throwable t) {
            return null;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i >= 0 ? s.substring(0, i).trim() : s.trim();
    }
}
