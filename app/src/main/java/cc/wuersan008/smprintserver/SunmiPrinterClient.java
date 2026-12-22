package cc.wuersan008.smprintserver;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * Minimal Binder client for Sunmi's built-in printer service (woyou.aidlservice.jiuiv5).
 *
 * We talk to the AIDL interface by hand instead of compiling the vendor AIDL files: the
 * transaction codes and wire format are stable and this keeps the APK free of any Sunmi
 * SDK dependency.
 */
public final class SunmiPrinterClient {

    public static final String PKG = "woyou.aidlservice.jiuiv5";
    public static final String ACTION = "woyou.aidlservice.jiuiv5.IWoyouService";
    private static final String DESCRIPTOR = ACTION;
    private static final String CALLBACK_DESCRIPTOR = "woyou.aidlservice.jiuiv5.ICallback";

    // IWoyouService transaction codes
    private static final int TX_GET_SERVICE_VERSION = 3;
    private static final int TX_PRINTER_INIT = 4;
    private static final int TX_GET_PRINTER_SERIAL = 6;
    private static final int TX_GET_PRINTER_VERSION = 7;
    private static final int TX_GET_PRINTER_MODAL = 8;
    private static final int TX_SEND_RAW_DATA = 11;
    private static final int TX_UPDATE_PRINTER_STATE = 32;

    private static final String TAG = "SunmiPrintServer";

    public interface Listener {
        void onPrinterBoundChanged(boolean bound);
        void onPrinterInfoChanged();
        void onPrinterStateChanged(int state);
        void onPrinterResult(int seq, boolean success, int code, String message);
    }

    private final Context context;
    private final Listener listener;

    private volatile IBinder binder;
    private volatile boolean bound;
    private volatile boolean binding;

    private volatile String serviceVersion = "";
    private volatile String printerSerial = "";
    private volatile String printerVersion = "";
    private volatile String printerModal = "";
    private volatile int printerState = -1;
    private volatile boolean stateKnown = false;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            synchronized (SunmiPrinterClient.this) {
                binder = service;
                bound = true;
                binding = false;
            }
            Log.i(TAG, "Printer service connected");
            listener.onPrinterBoundChanged(true);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (SunmiPrinterClient.this) {
                binder = null;
                bound = false;
                binding = false;
            }
            Log.w(TAG, "Printer service disconnected");
            listener.onPrinterBoundChanged(false);
        }
    };

    public SunmiPrinterClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public synchronized void bind() {
        if (bound || binding) return;
        Intent intent = new Intent(ACTION);
        intent.setPackage(PKG);
        try {
            binding = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
            if (!binding) {
                Log.w(TAG, "bindService returned false for printer service");
            }
        } catch (Throwable t) {
            binding = false;
            Log.e(TAG, "bindService failed", t);
        }
    }

    public synchronized void unbind() {
        if (bound || binding) {
            try {
                context.unbindService(connection);
            } catch (Throwable ignored) {
            }
        }
        binder = null;
        bound = false;
        binding = false;
    }

    public boolean isBound() {
        return bound && binder != null;
    }

    public String getServiceVersion() { return serviceVersion; }
    public String getPrinterSerial() { return printerSerial; }
    public String getPrinterVersion() { return printerVersion; }
    public String getPrinterModal() { return printerModal; }
    public int getLastState() { return printerState; }
    public boolean isStateKnown() { return stateKnown; }

    /** Refresh textual printer information. Should run on the printer executor. */
    public void refreshInfo() {
        String sv = trim(transactString(TX_GET_SERVICE_VERSION));
        String serial = trim(transactString(TX_GET_PRINTER_SERIAL));
        String version = trim(transactString(TX_GET_PRINTER_VERSION));
        String modal = trim(transactString(TX_GET_PRINTER_MODAL));
        boolean changed = false;
        if (sv != null && !sv.equals(serviceVersion)) { serviceVersion = sv; changed = true; }
        if (serial != null && !serial.equals(printerSerial)) { printerSerial = serial; changed = true; }
        if (version != null && !version.equals(printerVersion)) { printerVersion = version; changed = true; }
        if (modal != null && !modal.equals(printerModal)) { printerModal = modal; changed = true; }
        if (changed) listener.onPrinterInfoChanged();
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    /** Query the current Sunmi printer state. Should run on the printer executor. */
    public int updateState() {
        IBinder b = binder;
        if (b == null) return -1;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!b.transact(TX_UPDATE_PRINTER_STATE, data, reply, 0)) return -1;
            reply.readException();
            int state = reply.readInt();
            boolean changed = (state != printerState) || !stateKnown;
            printerState = state;
            stateKnown = true;
            if (changed) listener.onPrinterStateChanged(state);
            return state;
        } catch (Throwable t) {
            Log.w(TAG, "updatePrinterState failed: " + t);
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /**
     * Send normalised ESC/POS bytes to the service. Runs synchronously and enqueues on the
     * service's own task executor; returns true when the Binder call was accepted.
     */
    public boolean sendRawData(byte[] bytes, int seq) {
        IBinder b = binder;
        if (b == null) {
            listener.onPrinterResult(seq, false, -100,
                    AppLocale.getString(context, R.string.printer_error_not_connected));
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeByteArray(bytes);
            data.writeStrongBinder(new PrinterCallback(seq));
            if (!b.transact(TX_SEND_RAW_DATA, data, reply, 0)) {
                return false;
            }
            reply.readException();
            return true;
        } catch (RemoteException e) {
            Log.w(TAG, "sendRAWData failed: " + e);
            return false;
        } catch (Throwable t) {
            Log.e(TAG, "sendRAWData error", t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Reset the printer service's formatting state (ESC @). Used by the test print. */
    public boolean printerInit() {
        IBinder b = binder;
        if (b == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(new PrinterCallback(-1));
            if (!b.transact(TX_PRINTER_INIT, data, reply, 0)) return false;
            reply.readException();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private String transactString(int code) {
        IBinder b = binder;
        if (b == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!b.transact(code, data, reply, 0)) return null;
            reply.readException();
            return reply.readString();
        } catch (Throwable t) {
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Convert a Sunmi printer state code into a short localized string. */
    public static String stateName(Context context, int state) {
        switch (state) {
            case 1: return AppLocale.getString(context, R.string.printer_state_ready);
            case 2: return AppLocale.getString(context, R.string.printer_state_preparing);
            case 3: return AppLocale.getString(context, R.string.printer_state_comm_error);
            case 4: return AppLocale.getString(context, R.string.printer_state_paper_out);
            case 5: return AppLocale.getString(context, R.string.printer_state_overheat);
            case 6: return AppLocale.getString(context, R.string.printer_state_cover_open);
            case 7: return AppLocale.getString(context, R.string.printer_state_cutter_error);
            case 8: return AppLocale.getString(context, R.string.printer_state_cutter_recovered);
            case 9: return AppLocale.getString(context, R.string.printer_state_black_mark);
            case 505: return AppLocale.getString(context, R.string.printer_state_no_printer);
            case 507: return AppLocale.getString(context, R.string.printer_state_fw_failed);
            case -1: return AppLocale.getString(context, R.string.printer_state_unknown);
            default: return AppLocale.getString(context, R.string.printer_state_other, state);
        }
    }

    /** Backwards-compatible English-only helper (used by the alt_ui branch). */
    @Deprecated
    public static String stateName(int state) {
        return stateNameEnglish(state);
    }

    /** English-only state name for the ASCII test receipt. */
    public static String stateNameEnglish(int state) {
        switch (state) {
            case 1: return "Ready";
            case 2: return "Preparing printer";
            case 3: return "Communication error";
            case 4: return "Out of paper";
            case 5: return "Print head overheat";
            case 6: return "Cover open";
            case 7: return "Cutter error";
            case 8: return "Cutter recovered";
            case 9: return "Black mark not found";
            case 505: return "No printer detected";
            case 507: return "Firmware update failed";
            case -1: return "Unknown";
            default: return "State " + state;
        }
    }

    /**
     * Callback Binder handed to the printer service. ICallback is one-way; the service calls
     * back with job results and error details.
     */
    private final class PrinterCallback extends Binder {
        private final int seq;

        PrinterCallback(int seq) {
            this.seq = seq;
            attachInterface(null, CALLBACK_DESCRIPTOR);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            switch (code) {
                case 1: // onRunResult(boolean)
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    boolean ok = data.readInt() != 0;
                    listener.onPrinterResult(seq, ok, 0, null);
                    return true;
                case 2: // onReturnString(String)
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    data.readString();
                    return true;
                case 3: // onRaiseException(int, String)
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    int ecode = data.readInt();
                    String emsg = data.readString();
                    listener.onPrinterResult(seq, false, ecode, emsg);
                    return true;
                case 4: // onPrintResult(int, String)
                    data.enforceInterface(CALLBACK_DESCRIPTOR);
                    int pcode = data.readInt();
                    String pmsg = data.readString();
                    if (pcode != 0) listener.onPrinterResult(seq, false, pcode, pmsg);
                    return true;
                case INTERFACE_TRANSACTION:
                    reply.writeString(CALLBACK_DESCRIPTOR);
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }
}
