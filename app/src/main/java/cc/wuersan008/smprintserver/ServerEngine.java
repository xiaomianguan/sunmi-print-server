package cc.wuersan008.smprintserver;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Process-wide print server controller. It owns the Bluetooth SPP listener, the connection
 * to Sunmi's built-in printer service, the ESC/POS filter and (optionally) root helpers.
 * Both PrintServerService and MainActivity run in the same process and use this object.
 */
public final class ServerEngine implements SunmiPrinterClient.Listener,
        BluetoothSppServer.Callback, RootFeatures.Listener {

    private static final String TAG = LogStore.TAG;
    /** Name used by SumUp's Bixolon discovery: it lists any device starting with "SPP-". */
    private static final String SUMUP_SPOOF_NAME = "SPP-R210";
    private static final String DEFAULT_ORIGINAL_NAME = "Sunmi P1";

    public interface Listener {
        void onServerStateChanged();
    }

    private static ServerEngine instance;

    public static synchronized ServerEngine get(Context context) {
        if (instance == null) {
            instance = new ServerEngine(context.getApplicationContext());
        }
        return instance;
    }

    private final Context context;
    private final Prefs prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService printerQueue = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "printer-queue");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "server-timer");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger seqGen = new AtomicInteger(100);
    private final AtomicInteger printerInfoTick = new AtomicInteger(0);

    private final BluetoothAdapter adapter;
    private final SunmiPrinterClient printer;
    private final BluetoothSppServer spp;
    private final RootFeatures root;

    private volatile boolean serverStarted = false;
    private volatile boolean bluetoothOn = false;
    private volatile String adapterName = "";
    private volatile String adapterAddress = "";
    private volatile boolean discoverable = false;
    private volatile boolean listening = false;
    private volatile String listenError = "";
    private volatile boolean clientConnected = false;
    private volatile String clientDisplay = "";
    private volatile String clientAddress = "";
    private final AtomicLong bytesReceived = new AtomicLong();
    private final AtomicLong bytesForwarded = new AtomicLong();
    private final AtomicLong totalJobs = new AtomicLong();

    private volatile boolean printerBound = false;
    private volatile int printerState = -1;
    private volatile String printerModal = "";
    private volatile String printerSerial = "";
    private volatile String printerVersion = "";
    private volatile String serviceVersion = "";
    private volatile String lastPrinterError = "";

    private volatile int rootStatusRes = R.string.root_status_off;
    private volatile Object[] rootStatusArgs = null;
    private volatile boolean rootAvailable = false;
    private volatile boolean rootHelperReady = false;

    private final ConcurrentHashMap<Integer, Connection> connections = new ConcurrentHashMap<>();
    private volatile int lastClientId = 0;

    private final Runnable stateNotifier = new Runnable() {
        @Override
        public void run() {
            for (Listener l : listeners) {
                try {
                    l.onServerStateChanged();
                } catch (Throwable ignored) {
                }
            }
        }
    };

    private static final class Connection {
        final int id;
        final EscPosProcessor processor;
        final String name;
        final String address;
        final AtomicInteger jobs = new AtomicInteger(0);

        Connection(int id, EscPosProcessor processor, String name, String address) {
            this.id = id;
            this.processor = processor;
            this.name = name == null ? "" : name;
            this.address = address == null ? "" : address;
        }

        String displayName() {
            return name.length() > 0 ? name : address;
        }
    }

    private ServerEngine(Context context) {
        this.context = context;
        this.prefs = new Prefs(context);
        this.adapter = BluetoothAdapter.getDefaultAdapter();
        this.printer = new SunmiPrinterClient(context, this);
        this.spp = new BluetoothSppServer(context, this);
        this.root = new RootFeatures(context, this);
        this.rootStatusRes = prefs.isRootFeatures()
                ? R.string.root_status_enabled_idle : R.string.root_status_off;
        refreshBluetoothInfo(false);
        registerReceivers();
        printer.bind();
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, 1500, 2000, TimeUnit.MILLISECONDS);
    }

    // ---------------------------------------------------------------------------------------
    // Public state accessors (read by the UI)
    // ---------------------------------------------------------------------------------------

    public boolean isServerStarted() { return serverStarted; }
    public boolean isBluetoothOn() { return bluetoothOn; }
    public String getAdapterName() { return adapterName; }
    public String getAdapterAddress() { return adapterAddress; }
    public boolean isDiscoverable() { return discoverable; }
    public boolean isListening() { return listening; }
    public String getListenError() { return listenError; }
    public boolean isClientConnected() { return clientConnected; }
    public String getClientDisplay() { return clientDisplay; }
    public String getClientAddress() { return clientAddress; }
    public long getBytesReceived() { return bytesReceived.get(); }
    public long getBytesForwarded() { return bytesForwarded.get(); }
    public long getTotalJobs() { return totalJobs.get(); }
    public boolean isPrinterBound() { return printerBound; }
    public int getPrinterState() { return printerState; }
    public String getPrinterModal() { return printerModal; }
    public String getPrinterSerial() { return printerSerial; }
    public String getPrinterVersion() { return printerVersion; }
    public String getServiceVersion() { return serviceVersion; }
    public String getLastPrinterError() { return lastPrinterError; }
    public String getRootStatus() { return tr(rootStatusRes, rootStatusArgs); }
    public boolean isRootAvailable() { return rootAvailable; }
    public boolean isRootHelperReady() { return rootHelperReady; }
    public Prefs getPrefs() { return prefs; }
    public BluetoothAdapter getAdapter() { return adapter; }

    public void addListener(Listener l) {
        listeners.addIfAbsent(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyChanged() {
        mainHandler.removeCallbacks(stateNotifier);
        mainHandler.post(stateNotifier);
    }

    private String tr(int resId, Object... args) {
        return AppLocale.getString(context, resId, args);
    }

    // ---------------------------------------------------------------------------------------
    // Start / stop
    // ---------------------------------------------------------------------------------------

    public synchronized void startServer() {
        if (serverStarted) {
            startSpp();
            return;
        }
        serverStarted = true;
        prefs.setRunning(true);
        LogStore.add(tr(R.string.log_server_started));
        printer.bind();
        if (prefs.isRootFeatures()) {
            rootStatusRes = R.string.root_status_checking;
            rootStatusArgs = null;
            root.probe();
        }
        if (adapter == null) {
            LogStore.add(tr(R.string.log_no_bt_adapter));
        } else if (!adapter.isEnabled()) {
            LogStore.add(tr(R.string.log_bt_off_enabling));
            try {
                if (!adapter.enable()) {
                    LogStore.add(tr(R.string.log_bt_enable_failed));
                }
            } catch (Throwable t) {
                LogStore.add(tr(R.string.log_bt_enable_error, String.valueOf(t)));
            }
        } else {
            bluetoothOn = true;
            refreshBluetoothInfo(true);
            applyAdapterName();
            startSpp();
            enableDiscoverable();
        }
        notifyChanged();
    }

    /**
     * SumUp's Bixolon discovery only accepts device names starting with "SPP-", "SRP-", etc.
     * Advertise as an SPP-R210 while SumUp mode is enabled; restore the previous name when off.
     */
    private void applyAdapterName() {
        BluetoothAdapter a = adapter;
        if (a == null || !a.isEnabled()) return;
        String current = null;
        try {
            current = a.getName();
        } catch (Throwable ignored) {
        }
        if (prefs.isSumupMode()) {
            if (SUMUP_SPOOF_NAME.equals(current)) return;
            if (current != null && current.length() > 0 && !SUMUP_SPOOF_NAME.equals(current)) {
                prefs.setOriginalName(current);
            }
            try {
                boolean ok = a.setName(SUMUP_SPOOF_NAME);
                LogStore.add(tr(ok ? R.string.log_bt_name_set : R.string.log_bt_name_set_failed,
                        SUMUP_SPOOF_NAME));
            } catch (Throwable t) {
                LogStore.add(tr(R.string.log_bt_rename_error, String.valueOf(t.getMessage())));
            }
            refreshBluetoothInfo(true);
        } else if (SUMUP_SPOOF_NAME.equals(current)) {
            restoreOriginalAdapterName(a);
        }
    }

    private void restoreOriginalAdapterName(BluetoothAdapter a) {
        String saved = prefs.getOriginalName();
        if (saved == null || saved.length() == 0 || SUMUP_SPOOF_NAME.equals(saved)) {
            saved = DEFAULT_ORIGINAL_NAME;
        }
        try {
            boolean ok = a.setName(saved);
            LogStore.add(tr(ok ? R.string.log_bt_name_restored : R.string.log_bt_name_restore_failed,
                    saved));
        } catch (Throwable t) {
            LogStore.add(tr(R.string.log_bt_rename_error, String.valueOf(t.getMessage())));
        }
        refreshBluetoothInfo(true);
    }

    private void restoreAdapterNameIfSpoofed() {
        BluetoothAdapter a = adapter;
        if (a == null || !a.isEnabled()) return;
        String current = null;
        try {
            current = a.getName();
        } catch (Throwable ignored) {
        }
        if (SUMUP_SPOOF_NAME.equals(current)) {
            restoreOriginalAdapterName(a);
        }
    }

    public void setSumupModeEnabled(boolean enabled) {
        prefs.setSumupMode(enabled);
        LogStore.add(tr(enabled ? R.string.log_sumup_on : R.string.log_sumup_off));
        applyAdapterName();
        for (Connection c : connections.values()) {
            c.processor.setBixolonMode(enabled);
        }
        notifyChanged();
    }

    private void enableDiscoverable() {
        if (rootHelperReady) {
            root.makeDiscoverable();
        } else if (tryKeepDiscoverable()) {
            LogStore.add(tr(R.string.log_discoverable_kept));
        }
    }

    /**
     * Rootless best effort: on Android 6, BluetoothAdapter.setScanMode(int,int) is hidden
     * but only needs the normal BLUETOOTH permission, so reflecting into it keeps the
     * adapter discoverable indefinitely without any root. Returns false if blocked.
     */
    public boolean tryKeepDiscoverable() {
        BluetoothAdapter a = adapter;
        if (a == null || !a.isEnabled()) return false;
        try {
            Method t = BluetoothAdapter.class.getMethod("setDiscoverableTimeout", int.class);
            t.invoke(a, 0);
        } catch (Throwable ignored) {
        }
        try {
            Method m = BluetoothAdapter.class.getMethod("setScanMode", int.class, int.class);
            Object r = m.invoke(a, BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE, 0);
            if (Boolean.TRUE.equals(r)) {
                if (!discoverable) {
                    discoverable = true;
                    notifyChanged();
                }
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public boolean requestDiscoverable() {
        if (rootHelperReady) {
            root.makeDiscoverable();
            return true;
        }
        boolean ok = tryKeepDiscoverable();
        if (ok) LogStore.add(tr(R.string.log_discoverable_kept));
        return ok;
    }

    public synchronized void stopServer() {
        if (!serverStarted) return;
        serverStarted = false;
        prefs.setRunning(false);
        spp.stop();
        listening = false;
        clearCurrentConnection();
        restoreAdapterNameIfSpoofed();
        LogStore.add(tr(R.string.log_server_stopped));
        notifyChanged();
    }

    private void clearCurrentConnection() {
        for (Connection c : connections.values()) {
            try {
                c.processor.finish();
            } catch (Throwable ignored) {
            }
        }
        connections.clear();
        lastClientId = 0;
        clientConnected = false;
        clientDisplay = "";
        clientAddress = "";
    }

    private void refreshClientSummary() {
        if (connections.isEmpty()) {
            clientConnected = false;
            clientDisplay = "";
            clientAddress = "";
            return;
        }
        Connection c = connections.get(lastClientId);
        if (c == null) {
            for (Connection x : connections.values()) {
                c = x;
                break;
            }
        }
        clientConnected = c != null;
        if (c != null) {
            clientDisplay = c.displayName();
            clientAddress = c.address;
        }
    }

    private void startSpp() {
        if (!serverStarted) return;
        if (adapter == null) return;
        if (!adapter.isEnabled()) return;
        spp.start();
    }

    public void setRootFeaturesEnabled(boolean enabled) {
        prefs.setRootFeatures(enabled);
        if (enabled) {
            rootStatusRes = R.string.root_status_checking;
            rootStatusArgs = null;
            LogStore.add(tr(R.string.log_root_enabled));
            root.probe();
        } else {
            rootAvailable = false;
            rootHelperReady = false;
            rootStatusRes = R.string.root_status_off;
            rootStatusArgs = null;
            LogStore.add(tr(R.string.log_root_disabled));
        }
        notifyChanged();
    }

    // ---------------------------------------------------------------------------------------
    // Periodic tick: adapter properties and printer state
    // ---------------------------------------------------------------------------------------

    private void tick() {
        try {
            refreshBluetoothInfo(true);
            if (!printerBound) {
                if (!printer.isBound()) printer.bind();
            } else {
                final int n = printerInfoTick.incrementAndGet();
                printerQueue.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (!printer.isBound()) return;
                        printer.updateState();
                        if (n % 4 == 0 && (printerSerial.isEmpty() || n % 20 == 0)) {
                            printer.refreshInfo();
                        }
                    }
                });
            }
        } catch (Throwable t) {
            Log.w(TAG, "tick failed", t);
        }
    }

    private void refreshBluetoothInfo(boolean notify) {
        boolean changed = false;
        if (adapter != null) {
            boolean on = false;
            String name = null;
            String addr = null;
            boolean disc = false;
            try {
                on = adapter.isEnabled();
                name = adapter.getName();
                addr = adapter.getAddress();
                if (addr == null || addr.length() == 0 || "02:00:00:00:00:00".equals(addr)) {
                    // Android 6+ hides the real adapter address from apps; the Settings.Secure
                    // copy is still readable on Sunmi ROMs and is useful for the status screen.
                    try {
                        String real = Settings.Secure.getString(context.getContentResolver(), "bluetooth_address");
                        if (real != null && real.length() == 17) addr = real;
                    } catch (Throwable ignored) {
                    }
                }
                disc = on && adapter.getScanMode() == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
            } catch (Throwable ignored) {
            }
            if (on != bluetoothOn) { bluetoothOn = on; changed = true; }
            if (name != null && !name.equals(adapterName)) { adapterName = name; changed = true; }
            if (addr != null && !addr.equals(adapterAddress)) { adapterAddress = addr; changed = true; }
            if (disc != discoverable) { discoverable = disc; changed = true; }
        } else if (bluetoothOn) {
            bluetoothOn = false;
            changed = true;
        }
        if (changed && notify) notifyChanged();
    }

    // ---------------------------------------------------------------------------------------
    // Broadcast receivers
    // ---------------------------------------------------------------------------------------

    private void registerReceivers() {
        try {
            IntentFilter bt = new IntentFilter();
            bt.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            bt.addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
            bt.addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED);
            context.registerReceiver(bluetoothReceiver, bt);
        } catch (Throwable t) {
            Log.w(TAG, "register bluetooth receiver failed", t);
        }
        try {
            IntentFilter pairing = new IntentFilter();
            pairing.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
            pairing.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            pairing.setPriority(1000);
            context.registerReceiver(pairingReceiver, pairing);
        } catch (Throwable t) {
            Log.w(TAG, "register pairing receiver failed", t);
        }
    }

    private final BroadcastReceiver bluetoothReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (action == null) return;
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                LogStore.add(tr(R.string.log_bt_state, btStateName(state)));
                refreshBluetoothInfo(false);
                if (state == BluetoothAdapter.STATE_ON) {
                    bluetoothOn = true;
                    refreshBluetoothInfo(false);
                    if (serverStarted) {
                        applyAdapterName();
                        startSpp();
                        enableDiscoverable();
                    }
                } else if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    if (state == BluetoothAdapter.STATE_OFF) {
                        bluetoothOn = false;
                    }
                    if (serverStarted) {
                        spp.stop();
                        listening = false;
                        clearCurrentConnection();
                    }
                }
                notifyChanged();
            } else if (BluetoothAdapter.ACTION_SCAN_MODE_CHANGED.equals(action)) {
                int mode = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, BluetoothAdapter.ERROR);
                boolean disc = mode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
                if (disc != discoverable) {
                    discoverable = disc;
                    notifyChanged();
                }
            } else if (BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED.equals(action)) {
                String name = intent.getStringExtra(BluetoothAdapter.EXTRA_LOCAL_NAME);
                if (name != null) adapterName = name;
                notifyChanged();
            }
        }
    };

    private final BroadcastReceiver pairingReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(action)) {
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1);
                String addr = dev == null ? "?" : dev.getAddress();
                String name = "";
                try {
                    if (dev != null && dev.getName() != null) name = dev.getName();
                } catch (Throwable ignored) {
                }
                boolean confirmable = (variant == 2 || variant == 3);
                final String label = name.length() > 0 ? name + " (" + addr + ")" : addr;
                if (prefs.isRootFeatures() && rootHelperReady && confirmable
                        && root.isP1Bridge()) {
                    // Hold the ordered broadcast while the local root daemon confirms with the
                    // Bluetooth stack. Only abort it (which suppresses Settings' pairing dialog)
                    // when the stack accepted; on any failure finish() lets the dialog appear so
                    // the user can still tap Pair manually.
                    final BroadcastReceiver.PendingResult pending = goAsync();
                    LogStore.add(tr(R.string.log_auto_confirming_pairing, label));
                    root.confirmPairingChecked(addr, variant, new RootFeatures.ConfirmCallback() {
                        @Override
                        public void onResult(boolean ok) {
                            if (ok) {
                                LogStore.add(tr(R.string.log_auto_confirmed_pairing, label));
                                try {
                                    pending.abortBroadcast();
                                } catch (Throwable ignored) {
                                }
                            } else {
                                LogStore.add(tr(R.string.log_auto_confirm_failed, label));
                            }
                            try {
                                pending.finish();
                            } catch (Throwable ignored) {
                            }
                            notifyChanged();
                        }
                    });
                } else if (prefs.isRootFeatures() && rootHelperReady && confirmable) {
                    // Generic su helper: confirm asynchronously and always let the system dialog
                    // appear as the fallback.
                    LogStore.add(tr(R.string.log_auto_confirming_pairing, label));
                    root.confirmPairingChecked(addr, variant, new RootFeatures.ConfirmCallback() {
                        @Override
                        public void onResult(boolean ok) {
                            LogStore.add(ok
                                    ? tr(R.string.log_auto_confirmed_pairing, label)
                                    : tr(R.string.log_auto_confirm_failed, label));
                            notifyChanged();
                        }
                    });
                } else {
                    LogStore.add(tr(R.string.log_pairing_request,
                            name.length() > 0 ? name : addr, variant));
                    if (confirmable) {
                        LogStore.add(tr(R.string.log_pairing_tap_pair));
                    }
                }
            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                String addr = dev == null ? "?" : dev.getAddress();
                String name = "";
                try {
                    if (dev != null && dev.getName() != null) name = dev.getName();
                } catch (Throwable ignored) {
                }
                String label = name.length() > 0 ? (name + " (" + addr + ")") : addr;
                if (state == BluetoothDevice.BOND_BONDED) {
                    LogStore.add(tr(R.string.log_paired_with, label));
                } else if (state == BluetoothDevice.BOND_NONE) {
                    LogStore.add(tr(R.string.log_unpaired_from, label));
                }
            }
        }
    };

    private String btStateName(int state) {
        switch (state) {
            case BluetoothAdapter.STATE_OFF: return tr(R.string.bt_state_off);
            case BluetoothAdapter.STATE_TURNING_ON: return tr(R.string.bt_state_turning_on);
            case BluetoothAdapter.STATE_ON: return tr(R.string.bt_state_on);
            case BluetoothAdapter.STATE_TURNING_OFF: return tr(R.string.bt_state_turning_off);
            default: return tr(R.string.bt_state_other, state);
        }
    }

    // ---------------------------------------------------------------------------------------
    // BluetoothSppServer.Callback
    // ---------------------------------------------------------------------------------------

    @Override
    public void onListening(boolean secure) {
        listening = true;
        listenError = "";
        LogStore.add(tr(secure ? R.string.log_listening_secure : R.string.log_listening_insecure));
        notifyChanged();
    }

    @Override
    public void onListenError(String message) {
        listening = false;
        listenError = message == null ? tr(R.string.spp_error_unknown) : message;
        LogStore.add(tr(R.string.log_listen_error, listenError));
        notifyChanged();
    }

    @Override
    public void onListeningStopped() {
        if (listening) {
            listening = false;
            notifyChanged();
        }
    }

    @Override
    public void onClientConnected(final int clientId, String name, String address) {
        final Connection[] holder = new Connection[1];
        EscPosProcessor proc = new EscPosProcessor(new EscPosProcessor.Sink() {
            @Override
            public void onPrintData(byte[] data) {
                bytesForwarded.addAndGet(data.length);
                final int seq = seqGen.incrementAndGet();
                printerQueue.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (!printer.sendRawData(data, seq)) {
                            lastPrinterError = tr(R.string.printer_error_send_failed);
                        }
                    }
                });
            }

            @Override
            public void onStatusResponse(byte[] response) {
                spp.writeToClient(clientId, response);
            }

            @Override
            public void onEvent(String event) {
                Connection cc = holder[0];
                if ("INIT".equals(event)) {
                    int job = cc == null ? 0 : cc.jobs.incrementAndGet();
                    totalJobs.incrementAndGet();
                    LogStore.add(tr(R.string.log_job_started, job));
                } else if ("CUT".equals(event)) {
                    LogStore.add(tr(R.string.log_cut_forwarded));
                } else if ("IMAGE".equals(event) || (event != null && event.startsWith("RLE_IMAGE"))) {
                    LogStore.add(tr(R.string.log_image_forwarded));
                } else if ("DRAWER".equals(event)) {
                    LogStore.add(tr(R.string.log_drawer_ignored));
                }
                notifyChanged();
            }
        });
        proc.setBixolonMode(prefs.isSumupMode());
        proc.setPrinterState(printerState > 0 ? printerState : 1);
        proc.setPrinterSerial(printerSerial);
        Connection real = new Connection(clientId, proc, name, address);
        holder[0] = real;
        connections.put(clientId, real);
        lastClientId = clientId;
        refreshClientSummary();
        if (real.address.length() > 0) {
            LogStore.add(tr(R.string.log_client_connected_addr, real.displayName(), real.address));
        } else {
            LogStore.add(tr(R.string.log_client_connected, real.displayName()));
        }
        notifyChanged();
    }

    @Override
    public void onClientData(int clientId, byte[] data, int length) {
        Connection c = connections.get(clientId);
        if (c == null) return;
        bytesReceived.addAndGet(length);
        c.processor.feed(data, 0, length);
    }

    @Override
    public void onClientDisconnected(int clientId) {
        Connection c = connections.remove(clientId);
        if (c != null) c.processor.finish();
        if (lastClientId == clientId) lastClientId = 0;
        refreshClientSummary();
        LogStore.add(c != null
                ? tr(R.string.log_client_disconnected_name, c.displayName())
                : tr(R.string.log_client_disconnected));
        notifyChanged();
    }

    @Override
    public void onServerLog(String message) {
        if (message != null) Log.i(TAG, message);
    }

    // ---------------------------------------------------------------------------------------
    // SunmiPrinterClient.Listener
    // ---------------------------------------------------------------------------------------

    @Override
    public void onPrinterBoundChanged(boolean bound) {
        printerBound = bound;
        LogStore.add(tr(bound ? R.string.log_printer_connected : R.string.log_printer_disconnected));
        if (bound) {
            printerQueue.execute(new Runnable() {
                @Override
                public void run() {
                    printer.refreshInfo();
                    printer.updateState();
                }
            });
        }
        notifyChanged();
    }

    @Override
    public void onPrinterInfoChanged() {
        String sv = safeTrim(printer.getServiceVersion());
        String modal = safeTrim(printer.getPrinterModal());
        String serial = safeTrim(printer.getPrinterSerial());
        String version = safeTrim(printer.getPrinterVersion());
        boolean changed = false;
        if (sv != null && !sv.equals(serviceVersion)) { serviceVersion = sv; changed = true; }
        if (modal != null && !modal.equals(printerModal)) { printerModal = modal; changed = true; }
        if (serial != null && !serial.equals(printerSerial)) { printerSerial = serial; changed = true; }
        if (version != null && !version.equals(printerVersion)) { printerVersion = version; changed = true; }
        for (Connection c : connections.values()) c.processor.setPrinterSerial(printerSerial);
        if (changed) {
            LogStore.add(tr(R.string.log_printer_info,
                    printerModal, printerSerial, printerVersion, serviceVersion));
            notifyChanged();
        }
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    @Override
    public void onPrinterStateChanged(int state) {
        int old = printerState;
        printerState = state;
        for (Connection c : connections.values()) c.processor.setPrinterState(state);
        if (old != state) {
            LogStore.add(tr(R.string.log_printer_state, SunmiPrinterClient.stateName(context, state)));
            notifyChanged();
        }
    }

    @Override
    public void onPrinterResult(int seq, boolean success, int code, String message) {
        if (!success) {
            String msg = message != null
                    ? tr(R.string.log_printer_error_detail, code, message)
                    : tr(R.string.log_printer_error, code);
            if (!msg.equals(lastPrinterError)) {
                lastPrinterError = msg;
                LogStore.add(msg);
                notifyChanged();
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // RootFeatures.Listener
    // ---------------------------------------------------------------------------------------

    @Override
    public void onRootStatusChanged(boolean available, boolean helperReady,
                                    int messageRes, Object... messageArgs) {
        if (!prefs.isRootFeatures()) return;
        rootAvailable = available;
        rootHelperReady = helperReady;
        rootStatusRes = messageRes;
        rootStatusArgs = messageArgs;
        if (messageRes != 0) LogStore.add(tr(messageRes, messageArgs));
        if (helperReady && serverStarted && bluetoothOn) {
            root.makeDiscoverable();
        }
        notifyChanged();
    }

    @Override
    public void onRootLog(String message) {
        if (message != null) LogStore.add(message);
    }

    // ---------------------------------------------------------------------------------------
    // Test print
    // ---------------------------------------------------------------------------------------

    public void testPrint() {
        final byte[] receipt = buildTestReceipt();
        printerQueue.execute(new Runnable() {
            @Override
            public void run() {
                if (!printer.isBound()) {
                    LogStore.add(tr(R.string.log_test_print_not_connected));
                    return;
                }
                // Go through the same filter as Bluetooth clients so the test exercises it.
                EscPosProcessor p = new EscPosProcessor(new EscPosProcessor.Sink() {
                    @Override
                    public void onPrintData(byte[] data) {
                        printer.sendRawData(data, seqGen.incrementAndGet());
                    }

                    @Override
                    public void onStatusResponse(byte[] response) {
                    }

                    @Override
                    public void onEvent(String event) {
                    }
                });
                p.setPrinterState(printerState > 0 ? printerState : 1);
                p.setPrinterSerial(printerSerial);
                p.feed(receipt, 0, receipt.length);
                LogStore.add(tr(R.string.log_test_receipt_sent));
            }
        });
    }

    private byte[] buildTestReceipt() {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try {
            o.write(new byte[]{0x1B, 0x40}); // ESC @
            o.write(new byte[]{0x1B, 0x61, 0x01}); // center
            o.write(new byte[]{0x1D, 0x21, 0x11}); // double w/h
            o.write("SUNMI P1\n".getBytes("US-ASCII"));
            o.write(new byte[]{0x1D, 0x21, 0x00});
            o.write("PRINT SERVER\n".getBytes("US-ASCII"));
            o.write(new byte[]{0x1B, 0x61, 0x00}); // left
            o.write("--------------------------------\n".getBytes("US-ASCII"));
            o.write("Bluetooth SPP -> built-in printer\n".getBytes("US-ASCII"));
            o.write(("Status: " + SunmiPrinterClient.stateNameEnglish(printerState) + "\n").getBytes("US-ASCII"));
            String dt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date());
            o.write(("Time:   " + dt + "\n").getBytes("US-ASCII"));
            if (adapterName != null && adapterName.length() > 0) {
                o.write(("Name:   " + adapterName + "\n").getBytes("US-ASCII"));
            }
            o.write("--------------------------------\n".getBytes("US-ASCII"));
            // QR code (Sunmi's GS ( k parser)
            byte[] data = "https://sunmi.com".getBytes("US-ASCII");
            o.write(new byte[]{0x1B, 0x61, 0x01});
            writeQr(o, data);
            o.write("\n".getBytes("US-ASCII"));
            // Code128 barcode
            byte[] bc = "12345678".getBytes("US-ASCII");
            o.write(new byte[]{0x1D, 0x68, 80}); // height
            o.write(new byte[]{0x1D, 0x77, 2});  // width
            o.write(new byte[]{0x1D, 0x48, 2});  // HRI below
            o.write(new byte[]{0x1D, 0x66, 0});  // font A
            o.write(new byte[]{0x1D, 0x6B, 73, (byte) bc.length});
            o.write(bc);
            o.write("\n\n\n".getBytes("US-ASCII"));
            o.write(new byte[]{0x1D, 0x56, 66, 0}); // feed and partial cut
        } catch (IOException ignored) {
        }
        return o.toByteArray();
    }

    private static void writeQr(ByteArrayOutputStream o, byte[] data) throws IOException {
        // QR model/size: cn=49 fn=67 m=6
        o.write(new byte[]{0x1D, 0x28, 0x6B, 0x03, 0x00, 49, 67, 6});
        // Error correction M: cn=49 fn=69 m=49
        o.write(new byte[]{0x1D, 0x28, 0x6B, 0x03, 0x00, 49, 69, 49});
        // Store data: cn=49 fn=80 m=48 data
        int k = 3 + data.length;
        o.write(new byte[]{0x1D, 0x28, 0x6B, (byte) (k & 0xFF), (byte) ((k >> 8) & 0xFF), 49, 80, 48});
        o.write(data);
        // Print stored symbol: cn=49 fn=81 m=48
        o.write(new byte[]{0x1D, 0x28, 0x6B, 0x03, 0x00, 49, 81, 48});
    }
}
