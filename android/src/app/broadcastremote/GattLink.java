package app.broadcastremote;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * GATT connection to a paired/bonded BLE device that accepts commands (transport "gatt").
 * Finds the device (bonded devices first, then a scan), connects, writes every command to all writable
 * characteristics of the profile's service (like the original app) and reports notifications.
 * All public methods: main thread only. Commands sent while not connected wait in a short queue and are sent when ready.
 */
@SuppressLint("MissingPermission")
final class GattLink {
    interface Listener {
        void onLinkState(String text);

        void onRx(byte[] data);
    }

    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int MAX_QUEUE = 12;
    private static final long SCAN_MS = 15000;
    private static final long SPACING_MS = 70;

    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private final List<BluetoothGattCharacteristic> writeChars = new ArrayList<>();
    private final ArrayDeque<BluetoothGattCharacteristic> notifyQueue = new ArrayDeque<>();
    private Profile.Gatt cfg;
    private BluetoothGatt gatt;
    private String deviceName = "";
    private String state = "not connected";
    private boolean ready;
    private boolean connecting;
    private boolean scanning;
    private boolean busy;
    private boolean scanNext;               // the last direct connect failed: look for the device by scanning
    private int generation;                 // invalidates callbacks of an older connection

    GattLink(Context ctx, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.listener = l;
    }

    boolean isReady() {
        return ready;
    }

    String state() {
        return state;
    }

    String deviceName() {
        return deviceName;
    }

    /** Sends the command, connecting first if needed. */
    void send(Profile.Gatt config, byte[] data) {
        if (cfg != null && config != null && !same(cfg, config)) disconnect();
        cfg = config;
        while (queue.size() >= MAX_QUEUE) queue.pollFirst();
        queue.addLast(data);
        if (ready) pump();
        else if (!connecting) connect();
    }

    private static boolean same(Profile.Gatt a, Profile.Gatt b) {
        return a.deviceName.equals(b.deviceName) && a.address.equals(b.address) && a.service.equals(b.service);
    }

    void disconnect() {
        generation++;
        stopScan();
        ready = false;
        connecting = false;
        busy = false;
        queue.clear();
        writeChars.clear();
        notifyQueue.clear();
        if (gatt != null) {
            try {
                gatt.disconnect();
                gatt.close();
            } catch (RuntimeException ignored) {
            }
            gatt = null;
        }
        setState("not connected");
    }

    private void setState(String s) {
        state = s;
        listener.onLinkState(s);
    }

    // ---------------------------------------------------------------- connect

    private boolean matches(BluetoothDevice d) {
        if (!cfg.address.isEmpty() && cfg.address.equalsIgnoreCase(d.getAddress())) return true;
        String n = d.getName();
        return !cfg.deviceName.isEmpty() && n != null && n.startsWith(cfg.deviceName);
    }

    private void connect() {
        BluetoothAdapter adapter = ctx.getSystemService(BluetoothManager.class).getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            setState("Bluetooth is off");
            return;
        }
        connecting = true;
        if (!scanNext) {
            for (BluetoothDevice d : adapter.getBondedDevices()) {
                if (matches(d)) {
                    open(d);
                    return;
                }
            }
        }
        scan(adapter);
    }

    private void scan(BluetoothAdapter adapter) {
        BluetoothLeScanner s = adapter.getBluetoothLeScanner();
        if (s == null) {
            connecting = false;
            setState("scan not possible");
            return;
        }
        final int gen = ++generation;
        scanning = true;
        setState("searching " + label() + " ...");
        try {
            s.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCb);
        } catch (SecurityException e) {
            scanning = false;
            connecting = false;
            setState("scan permission missing");
            return;
        }
        ui.postDelayed(() -> {
            if (gen == generation && scanning) {
                stopScan();
                connecting = false;
                queue.clear();
                setState("device not found (" + label() + ")");
            }
        }, SCAN_MS);
    }

    private String label() {
        return !cfg.deviceName.isEmpty() ? cfg.deviceName + "*" : cfg.address;
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            final BluetoothDevice d = r.getDevice();
            ui.post(() -> {
                if (scanning && cfg != null && matches(d)) {
                    stopScan();
                    scanNext = false;
                    open(d);
                }
            });
        }

        @Override
        public void onScanFailed(int errorCode) {
            ui.post(() -> {
                scanning = false;
                connecting = false;
                setState("scan failed " + errorCode);
            });
        }
    };

    private void stopScan() {
        if (!scanning) return;
        scanning = false;
        try {
            BluetoothLeScanner s = ctx.getSystemService(BluetoothManager.class).getAdapter().getBluetoothLeScanner();
            if (s != null) s.stopScan(scanCb);
        } catch (RuntimeException ignored) {
        }
    }

    private void open(BluetoothDevice d) {
        deviceName = d.getName() == null ? d.getAddress() : d.getName();
        setState("connecting " + deviceName + " ...");
        final int gen = ++generation;
        gatt = d.connectGatt(ctx, false, new Callback(gen), BluetoothDevice.TRANSPORT_LE);
    }

    // ---------------------------------------------------------------- GATT callbacks (binder threads: hop to the main thread)

    private final class Callback extends BluetoothGattCallback {
        private final int gen;

        Callback(int gen) {
            this.gen = gen;
        }

        @Override
        public void onConnectionStateChange(final BluetoothGatt g, final int status, final int newState) {
            ui.post(() -> {
                if (gen != generation) {
                    g.close();
                    return;
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    setState("connected, discovering services ...");
                    g.requestMtu(64);
                } else {
                    boolean wasReady = ready;
                    ready = false;
                    connecting = false;
                    busy = false;
                    writeChars.clear();
                    g.close();
                    if (gatt == g) gatt = null;
                    if (!wasReady) scanNext = true;          // never got ready: next time search by scanning
                    queue.clear();
                    setState("disconnected (" + status + ")");
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            ui.post(() -> {
                if (gen == generation) g.discoverServices();
            });
        }

        @Override
        public void onServicesDiscovered(final BluetoothGatt g, int status) {
            ui.post(() -> {
                if (gen != generation) return;
                BluetoothGattService svc = g.getService(UUID.fromString(cfg.service));
                if (svc == null) {
                    connecting = false;
                    queue.clear();
                    setState("service " + cfg.service.substring(4, 8) + " not found on " + deviceName);
                    return;
                }
                writeChars.clear();
                notifyQueue.clear();
                for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
                    int p = c.getProperties();
                    if ((p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0) writeChars.add(c);
                    if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) notifyQueue.add(c);
                }
                if (writeChars.isEmpty()) {
                    connecting = false;
                    queue.clear();
                    setState("no writable characteristic in the service");
                    return;
                }
                ready = true;
                connecting = false;
                setState("ready: " + deviceName);
                nextNotify(g);
                pump();
            });
        }

        @Override
        public void onDescriptorWrite(final BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            ui.post(() -> {
                if (gen == generation) nextNotify(g);
            });
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            final byte[] v = c.getValue();
            if (v != null) ui.post(() -> listener.onRx(v));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, final byte[] v) {
            ui.post(() -> listener.onRx(v));
        }
    }

    private void nextNotify(BluetoothGatt g) {
        BluetoothGattCharacteristic c = notifyQueue.pollFirst();
        if (c == null) return;
        g.setCharacteristicNotification(c, true);
        BluetoothGattDescriptor d = c.getDescriptor(CCCD);
        if (d == null) {
            nextNotify(g);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        } else {
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            g.writeDescriptor(d);
        }
    }

    // ---------------------------------------------------------------- writing

    private void pump() {
        if (busy || !ready || gatt == null) return;
        byte[] b = queue.pollFirst();
        if (b == null) return;
        busy = true;
        for (BluetoothGattCharacteristic c : writeChars) write(gatt, c, b);
        final int gen = generation;
        ui.postDelayed(() -> {
            if (gen != generation) return;
            busy = false;
            pump();
        }, SPACING_MS);
    }

    @SuppressWarnings("deprecation")
    private static void write(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] b) {
        int type = (c.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, b, type);
        } else {
            c.setWriteType(type);
            c.setValue(b);
            g.writeCharacteristic(c);
        }
    }
}
