package cc.wuersan008.smprintserver;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bluetooth Classic SPP server. Advertises the standard Serial Port Profile UUID so ordinary
 * Bluetooth printer clients (RawBT, Loyverse POS, SumUp, generic ESC/POS apps) can pair with
 * this device and open an RFCOMM stream to us.
 *
 * Several clients may be connected at once. SumUp's Bixolon driver keeps the main JavaPOS
 * connection open while it opens a second short-lived socket to poll real-time status bytes.
 */
public final class BluetoothSppServer {

    public static final UUID SPP_UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final String SERVICE_NAME = "Sunmi Printer";
    private static final String TAG = "SunmiPrintServer";
    private static final int MAX_CLIENTS = 8;

    public interface Callback {
        void onListening(boolean secure);
        void onListenError(String message);
        void onListeningStopped();
        void onClientConnected(int clientId, String name, String address);
        void onClientData(int clientId, byte[] data, int length);
        void onClientDisconnected(int clientId);
        void onServerLog(String message);
    }

    private final Context context;
    private final BluetoothAdapter adapter;
    private final Callback callback;
    private final Object lock = new Object();

    private volatile boolean running = false;
    /** Guarded by lock. Incremented on every start/stop so stale threads become no-ops. */
    private int generation = 0;
    private Thread acceptThread;
    private BluetoothServerSocket serverSocket;
    private final Map<Integer, Client> clients = new HashMap<>();
    private int nextClientId = 1;

    private static final class Client {
        final int id;
        final BluetoothSocket socket;
        final String name;
        final String address;
        final Object writeLock = new Object();
        volatile boolean closed = false;
        Thread readerThread;

        Client(int id, BluetoothSocket socket, String name, String address) {
            this.id = id;
            this.socket = socket;
            this.name = name;
            this.address = address;
        }

        void closeQuietly() {
            closed = true;
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public BluetoothSppServer(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.adapter = BluetoothAdapter.getDefaultAdapter();
        this.callback = callback;
    }

    private boolean isActiveLocked(int gen) {
        return running && generation == gen;
    }

    private boolean isActive(int gen) {
        synchronized (lock) {
            return running && generation == gen;
        }
    }

    public void start() {
        final int myGen;
        synchronized (lock) {
            if (adapter == null) {
                callback.onListenError(AppLocale.getString(context, R.string.spp_error_no_adapter));
                return;
            }
            if (running && acceptThread != null && acceptThread.isAlive()) return;
            running = true;
            myGen = ++generation;
            acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop(myGen);
                }
            }, "spp-accept");
            acceptThread.start();
        }
    }

    public void stop() {
        Thread t;
        BluetoothServerSocket ss;
        List<Client> toClose;
        synchronized (lock) {
            running = false;
            generation++;
            t = acceptThread;
            acceptThread = null;
            ss = serverSocket;
            serverSocket = null;
            toClose = new ArrayList<>(clients.values());
            clients.clear();
        }
        if (ss != null) {
            try { ss.close(); } catch (Throwable ignored) {}
        }
        for (Client c : toClose) c.closeQuietly();
        if (t != null && t != Thread.currentThread()) t.interrupt();
    }

    public void disconnectClient(int clientId) {
        Client c;
        synchronized (lock) {
            c = clients.remove(clientId);
        }
        if (c != null) c.closeQuietly();
    }

    public void disconnectAllClients() {
        List<Client> toClose;
        synchronized (lock) {
            toClose = new ArrayList<>(clients.values());
            clients.clear();
        }
        for (Client c : toClose) c.closeQuietly();
    }

    public int getClientCount() {
        synchronized (lock) {
            return clients.size();
        }
    }

    private void acceptLoop(int myGen) {
        callback.onServerLog("Starting RFCOMM listener");
        boolean reportedError = false;
        while (isActive(myGen)) {
            if (adapter == null || !adapter.isEnabled()) break;
            BluetoothServerSocket server = null;
            boolean secure = true;
            try {
                try {
                    server = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID);
                } catch (IOException e) {
                    if (!isActive(myGen)) break;
                    secure = false;
                    server = adapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID);
                }
                synchronized (lock) {
                    if (!isActiveLocked(myGen)) {
                        try { server.close(); } catch (Throwable ignored) {}
                        break;
                    }
                    serverSocket = server;
                }
                reportedError = false;
                if (isActive(myGen)) callback.onListening(secure);
                while (isActive(myGen)) {
                    BluetoothSocket socket = server.accept();
                    if (!isActive(myGen)) {
                        try { socket.close(); } catch (Throwable ignored) {}
                        break;
                    }
                    if (socket == null) continue;
                    handleNewClient(myGen, socket);
                }
            } catch (SecurityException se) {
                if (isActive(myGen)) {
                    callback.onListenError(AppLocale.getString(context, R.string.spp_error_permission_denied));
                    Log.e(TAG, "SPP listen permission error", se);
                }
                break;
            } catch (IOException e) {
                if (isActive(myGen) && !reportedError) {
                    reportedError = true;
                    callback.onListenError(String.valueOf(e.getMessage()));
                }
                if (isActive(myGen)) Log.w(TAG, "SPP accept failed: " + e);
            } catch (Throwable t) {
                if (isActive(myGen)) {
                    callback.onListenError(String.valueOf(t.getMessage()));
                    Log.e(TAG, "SPP accept error", t);
                }
            } finally {
                synchronized (lock) {
                    if (serverSocket == server) serverSocket = null;
                }
                try {
                    if (server != null) server.close();
                } catch (Throwable ignored) {
                }
            }
            if (!isActive(myGen)) break;
            if (adapter == null || !adapter.isEnabled()) break;
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                if (!isActive(myGen)) break;
            }
        }
        boolean wasCurrent = false;
        synchronized (lock) {
            if (generation == myGen) {
                running = false;
                acceptThread = null;
                wasCurrent = true;
            }
        }
        if (wasCurrent) callback.onListeningStopped();
    }

    private void handleNewClient(int myGen, BluetoothSocket socket) {
        BluetoothDevice device = socket.getRemoteDevice();
        String address = "unknown";
        String name = null;
        try {
            if (device != null) {
                address = device.getAddress();
                name = device.getName();
            }
        } catch (Throwable ignored) {
        }
        final Client client;
        synchronized (lock) {
            if (!isActiveLocked(myGen)) {
                try { socket.close(); } catch (Throwable ignored) {}
                return;
            }
            if (clients.size() >= MAX_CLIENTS) {
                try { socket.close(); } catch (Throwable ignored) {}
                return;
            }
            int id = nextClientId++;
            if (id <= 0) id = nextClientId = 1;
            client = new Client(id, socket, name == null ? address : name, address);
            clients.put(id, client);
        }
        if (!isActive(myGen)) {
            synchronized (lock) {
                if (clients.get(client.id) == client) clients.remove(client.id);
            }
            client.closeQuietly();
            return;
        }
        callback.onClientConnected(client.id, client.name, client.address);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                clientLoop(myGen, client);
            }
        }, "spp-client-" + address + "-" + client.id);
        client.readerThread = t;
        t.start();
    }

    private void clientLoop(int myGen, Client client) {
        try {
            InputStream in = client.socket.getInputStream();
            byte[] buf = new byte[4096];
            while (isActive(myGen) && !client.closed) {
                int n = in.read(buf);
                if (n < 0) break;
                if (n > 0) {
                    boolean active;
                    synchronized (lock) {
                        active = isActiveLocked(myGen) && clients.get(client.id) == client;
                    }
                    if (!active) break;
                    try {
                        callback.onClientData(client.id, buf, n);
                    } catch (Throwable t) {
                        Log.e(TAG, "client data handler failed", t);
                    }
                }
            }
        } catch (Throwable t) {
            if (isActive(myGen)) Log.w(TAG, "SPP client loop ended: " + t);
        } finally {
            client.closeQuietly();
            boolean wasActive = false;
            synchronized (lock) {
                if (clients.get(client.id) == client) {
                    clients.remove(client.id);
                    wasActive = isActiveLocked(myGen);
                }
            }
            if (wasActive) callback.onClientDisconnected(client.id);
        }
    }

    /** Send bytes (status replies) back to a specific connected client. */
    public void writeToClient(int clientId, byte[] data) {
        if (data == null || data.length == 0) return;
        Client c;
        synchronized (lock) {
            c = clients.get(clientId);
        }
        if (c == null || c.closed) return;
        synchronized (c.writeLock) {
            try {
                OutputStream out = c.socket.getOutputStream();
                out.write(data);
                out.flush();
            } catch (IOException e) {
                Log.w(TAG, "writeToClient failed: " + e);
                c.closeQuietly();
            }
        }
    }
}
