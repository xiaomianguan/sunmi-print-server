package cc.wuersan008.smprintserver;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.os.Looper;

import java.lang.reflect.Method;

/**
 * Tiny entry point executed as root through app_process:
 *
 *   su -c "CLASSPATH=<apk> app_process /system/bin cc.wuersan008.smprintserver.RootHelper ..."
 *
 * As uid 0 it passes the BLUETOOTH_PRIVILEGED checks that normal apps cannot, which lets
 * us keep the adapter discoverable forever and auto-confirm SSP pairing requests.
 */
public final class RootHelper {

    private RootHelper() {
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignored) {
        }
        try {
            if (args == null || args.length == 0) {
                System.out.println("ROOTHELPER_USAGE");
                return;
            }
            String cmd = args[0];
            if ("ping".equals(cmd)) {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                System.out.println("ROOTHELPER_OK uid=" + android.os.Process.myUid()
                        + " adapter=" + (adapter != null)
                        + " enabled=" + (adapter != null && adapter.isEnabled()));
                return;
            }
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                System.out.println("ROOTHELPER_ERR no adapter");
                return;
            }
            if ("discoverable".equals(cmd)) {
                // BluetoothAdapter.setScanMode(int mode, int duration) is hidden.
                // SCAN_MODE_CONNECTABLE_DISCOVERABLE = 23, duration 0 = no timeout.
                Method m = BluetoothAdapter.class.getMethod("setScanMode", int.class, int.class);
                Object result = m.invoke(adapter, 23, 0);
                System.out.println("ROOTHELPER_DISCOVERABLE " + result);
                return;
            }
            if ("confirm".equals(cmd)) {
                if (args.length < 3) {
                    System.out.println("ROOTHELPER_ERR args");
                    return;
                }
                String mac = args[1];
                int variant = Integer.parseInt(args[2]);
                BluetoothDevice device = adapter.getRemoteDevice(mac);
                if (variant == 2 || variant == 3) {
                    Method m = BluetoothDevice.class.getMethod("setPairingConfirmation", boolean.class);
                    Object result = m.invoke(device, true);
                    System.out.println("ROOTHELPER_CONFIRM " + result);
                } else {
                    System.out.println("ROOTHELPER_SKIP variant=" + variant);
                }
            }
        } catch (Throwable t) {
            System.out.println("ROOTHELPER_ERR " + t);
            t.printStackTrace();
        }
    }
}
