package io.github.npracucci.smartled;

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
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native BLE GATT manager for ISP- / IDL- / ULK- LED controllers (service 0xFFF0).
 * Keeps the connection alive inside LedBleService independently from the WebView lifecycle.
 */
@SuppressLint("MissingPermission")
public class LedBleManager {
    private static final String TAG = "LedBleManager";
    private static final String PREFS = "led_ble_prefs";
    private static final String KEY_LAST_ADDR = "last_addr";
    private static final String KEY_LAST_NAME = "last_name";

    public static final UUID SVC_UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb");
    public static final UUID CMD_UUID = UUID.fromString("d44bc439-abfd-45a2-b575-925416129600");
    public static final UUID NOTIFY_UUID = UUID.fromString("d44bc439-abfd-45a2-b575-925416129601");
    public static final UUID BULK_UUID = UUID.fromString("d44bc439-abfd-45a2-b575-92541612960a");
    public static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public static class ScannedDevice {
        public final String name;
        public final String address;
        public final int rssi;

        public ScannedDevice(String name, String address, int rssi) {
            this.name = name;
            this.address = address;
            this.rssi = rssi;
        }
    }

    public interface ScanListener {
        void onComplete(List<ScannedDevice> devices);
        void onError(String message);
    }

    public interface WriteCallback {
        void onResult(boolean ok, String error);
    }

    public interface Listener {
        void onState(String state, String name, String address, int mtu, boolean acks, String reason);
        void onNotify(byte[] data);
    }

    private static class WriteReq {
        final BluetoothGattCharacteristic ch;
        final byte[] data;
        final int writeType;
        final WriteCallback cb;

        WriteReq(BluetoothGattCharacteristic ch, byte[] data, int writeType, WriteCallback cb) {
            this.ch = ch;
            this.data = data;
            this.writeType = writeType;
            this.cb = cb;
        }
    }

    private static LedBleManager instance;

    public static synchronized LedBleManager getInstance(Context ctx) {
        if (instance == null) {
            instance = new LedBleManager(ctx.getApplicationContext());
        }
        return instance;
    }

    private final Context appCtx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final ConcurrentLinkedQueue<WriteReq> writeQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean writeInFlight = new AtomicBoolean(false);
    private WriteReq activeWrite = null;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic chCmd;
    private BluetoothGattCharacteristic chBulk;
    private BluetoothGattCharacteristic chNotify;
    private volatile boolean ready = false;
    private volatile boolean hasNotify = false;
    private volatile boolean userDisc = false;
    private volatile int mtu = 23;
    private volatile String currentAddr = "";
    private volatile String currentName = "";
    private int reconnectAttempt = 0;
    private boolean scanning = false;
    private Listener listener;

    private final Runnable writeWatchdog = () -> {
        WriteReq req = activeWrite;
        activeWrite = null;
        writeInFlight.set(false);
        if (req != null && req.cb != null) {
            req.cb.onResult(true, null);
        }
        drainWrites();
    };

    private final Runnable mtuFallback = () -> {
        BluetoothGatt g = gatt;
        if (g != null && chCmd == null && !ready) {
            Log.w(TAG, "MTU timeout, proceeding to discoverServices()");
            g.discoverServices();
        }
    };

    private final Runnable reconnectTask = new Runnable() {
        @Override
        public void run() {
            if (userDisc || ready || currentAddr == null || currentAddr.isEmpty()) return;
            Log.i(TAG, "Reconnect attempt " + (reconnectAttempt + 1) + " to " + currentAddr);
            connectInternal(currentAddr, currentName, true);
        }
    };

    private LedBleManager(Context appCtx) {
        this.appCtx = appCtx;
        this.prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public boolean isAvailable() {
        BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null && bm.getAdapter() != null;
    }

    public boolean isEnabled() {
        BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
        return bm != null && bm.getAdapter() != null && bm.getAdapter().isEnabled();
    }

    public boolean isConnected() {
        return ready && gatt != null && chCmd != null;
    }

    public String getCurrentName() {
        return currentName != null && !currentName.isEmpty() ? currentName : getSavedName();
    }

    public String getCurrentAddress() {
        return currentAddr != null && !currentAddr.isEmpty() ? currentAddr : getSavedAddress();
    }

    public int getMtu() {
        return mtu;
    }

    public boolean hasNotify() {
        return hasNotify;
    }

    public String getSavedAddress() {
        return prefs.getString(KEY_LAST_ADDR, "");
    }

    public String getSavedName() {
        return prefs.getString(KEY_LAST_NAME, "");
    }

    private void saveDevice(String addr, String name) {
        prefs.edit()
            .putString(KEY_LAST_ADDR, addr != null ? addr : "")
            .putString(KEY_LAST_NAME, name != null ? name : "")
            .apply();
    }

    public static boolean isTargetName(String name) {
        if (name == null) return false;
        return name.startsWith("ISP-") || name.startsWith("IDL-") || name.startsWith("ULK-");
    }

    public void scanDevices(long timeoutMs, ScanListener cb) {
        BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            cb.onError("Bluetooth spento o non disponibile");
            return;
        }
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            cb.onError("Scanner BLE non disponibile");
            return;
        }
        if (scanning) {
            cb.onError("Scansione già in corso");
            return;
        }

        Map<String, ScannedDevice> found = new LinkedHashMap<>();
        ScanCallback sc = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice dev = result.getDevice();
                if (dev == null) return;
                String name = dev.getName();
                if (name == null && result.getScanRecord() != null) {
                    name = result.getScanRecord().getDeviceName();
                }
                if (!isTargetName(name)) return;
                String addr = dev.getAddress();
                found.put(addr, new ScannedDevice(name, addr, result.getRssi()));
            }

            @Override
            public void onScanFailed(int errorCode) {
                scanning = false;
                cb.onError("Errore scansione BLE: " + errorCode);
            }
        };

        try {
            scanning = true;
            ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
            scanner.startScan(null, settings, sc);
            main.postDelayed(() -> {
                try {
                    scanner.stopScan(sc);
                } catch (Exception ignored) {}
                scanning = false;
                cb.onComplete(new ArrayList<>(found.values()));
            }, Math.max(1500, Math.min(timeoutMs, 10000)));
        } catch (Exception e) {
            scanning = false;
            cb.onError(e.getMessage() != null ? e.getMessage() : "Impossibile avviare la scansione");
        }
    }

    public void connect(String address, String name) {
        if (address == null || address.isEmpty()) {
            emitState("off", "", "", mtu, false, "Indirizzo dispositivo mancante");
            return;
        }
        userDisc = false;
        reconnectAttempt = 0;
        main.removeCallbacks(reconnectTask);
        currentAddr = address;
        currentName = name != null ? name : "";
        saveDevice(currentAddr, currentName);
        connectInternal(address, currentName, false);
    }

    private void connectInternal(String address, String name, boolean isRetry) {
        BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        if (adapter == null || !adapter.isEnabled()) {
            emitState("off", name, address, mtu, false, "Bluetooth spento");
            return;
        }

        closeGattOnly();
        emitState("busy", name, address, mtu, false, isRetry ? "Riconnessione…" : "Connessione…");

        try {
            BluetoothDevice dev = adapter.getRemoteDevice(address);
            if ((name == null || name.isEmpty()) && dev.getName() != null) {
                currentName = dev.getName();
            }
            gatt = dev.connectGatt(appCtx, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (Exception e) {
            Log.e(TAG, "connectGatt failed", e);
            emitState("off", name, address, mtu, false, e.getMessage());
        }
    }

    public void disconnectUser() {
        userDisc = true;
        reconnectAttempt = 0;
        main.removeCallbacks(reconnectTask);
        String nm = currentName;
        String ad = currentAddr;
        closeGattOnly();
        emitState("off", nm, ad, mtu, false, "user");
    }

    private void closeGattOnly() {
        ready = false;
        hasNotify = false;
        chCmd = null;
        chBulk = null;
        chNotify = null;
        main.removeCallbacks(mtuFallback);
        main.removeCallbacks(writeWatchdog);
        clearWriteQueue("disconnessa");
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) {}
            try { g.close(); } catch (Exception ignored) {}
        }
    }

    private void clearWriteQueue(String reason) {
        WriteReq active = activeWrite;
        activeWrite = null;
        writeInFlight.set(false);
        if (active != null && active.cb != null) {
            active.cb.onResult(false, reason);
        }
        WriteReq r;
        while ((r = writeQueue.poll()) != null) {
            if (r.cb != null) r.cb.onResult(false, reason);
        }
    }

    public void writeCmd(byte[] data, WriteCallback cb) {
        enqueueWrite(chCmd, data, cb);
    }

    public void writeBulk(byte[] data, WriteCallback cb) {
        enqueueWrite(chBulk, data, cb);
    }

    private void enqueueWrite(BluetoothGattCharacteristic ch, byte[] data, WriteCallback cb) {
        if (!ready || gatt == null || ch == null) {
            if (cb != null) cb.onResult(false, "Striscia non connessa");
            return;
        }
        int props = ch.getProperties();
        int wt = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
            ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        writeQueue.add(new WriteReq(ch, data, wt, cb));
        drainWrites();
    }

    private void drainWrites() {
        if (!writeInFlight.compareAndSet(false, true)) return;
        WriteReq req = writeQueue.poll();
        if (req == null) {
            writeInFlight.set(false);
            return;
        }
        BluetoothGatt g = gatt;
        if (!ready || g == null) {
            writeInFlight.set(false);
            if (req.cb != null) req.cb.onResult(false, "Connessione persa");
            return;
        }

        activeWrite = req;
        boolean started;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int status = g.writeCharacteristic(req.ch, req.data, req.writeType);
                started = (status == android.bluetooth.BluetoothStatusCodes.SUCCESS);
            } else {
                req.ch.setWriteType(req.writeType);
                req.ch.setValue(req.data);
                started = g.writeCharacteristic(req.ch);
            }
        } catch (Exception e) {
            Log.e(TAG, "writeCharacteristic error", e);
            started = false;
        }

        if (!started) {
            activeWrite = null;
            writeInFlight.set(false);
            if (req.cb != null) req.cb.onResult(false, "writeCharacteristic rifiutata");
            main.post(this::drainWrites);
        } else {
            main.removeCallbacks(writeWatchdog);
            main.postDelayed(writeWatchdog, 250);
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (g != gatt) return;
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "Connected to " + currentAddr + ", requesting MTU 185");
                reconnectAttempt = 0;
                main.removeCallbacks(reconnectTask);
                main.postDelayed(mtuFallback, 2500);
                try {
                    if (!g.requestMtu(185)) {
                        main.removeCallbacks(mtuFallback);
                        g.discoverServices();
                    }
                } catch (Exception e) {
                    main.removeCallbacks(mtuFallback);
                    g.discoverServices();
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "Disconnected status=" + status + " userDisc=" + userDisc);
                boolean wasUser = userDisc;
                String nm = currentName;
                String ad = currentAddr;
                closeGattOnly();
                if (wasUser) {
                    emitState("off", nm, ad, mtu, false, "user");
                } else {
                    emitState("off", nm, ad, mtu, false, "lost");
                    scheduleReconnect();
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int newMtu, int status) {
            if (g != gatt) return;
            main.removeCallbacks(mtuFallback);
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mtu = newMtu;
                Log.i(TAG, "MTU negotiated: " + mtu);
            }
            if (!ready) {
                g.discoverServices();
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (g != gatt) return;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "discoverServices failed status=" + status);
                emitState("off", currentName, currentAddr, mtu, false, "servizi non trovati");
                closeGattOnly();
                return;
            }
            BluetoothGattService svc = g.getService(SVC_UUID);
            if (svc == null) {
                Log.e(TAG, "Service 0xFFF0 not found");
                emitState("off", currentName, currentAddr, mtu, false, "servizio 0xFFF0 assente");
                closeGattOnly();
                return;
            }
            chCmd = svc.getCharacteristic(CMD_UUID);
            chBulk = svc.getCharacteristic(BULK_UUID);
            chNotify = svc.getCharacteristic(NOTIFY_UUID);
            if (chCmd == null) {
                emitState("off", currentName, currentAddr, mtu, false, "caratteristica TX assente");
                closeGattOnly();
                return;
            }
            enableNotifyAndReady(g);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor desc, int status) {
            if (g != gatt) return;
            if (CCCD_UUID.equals(desc.getUuid()) && !ready) {
                hasNotify = (status == BluetoothGatt.GATT_SUCCESS);
                markReady();
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            if (g != gatt) return;
            main.removeCallbacks(writeWatchdog);
            WriteReq req = activeWrite;
            activeWrite = null;
            writeInFlight.set(false);
            if (req != null && req.cb != null) {
                req.cb.onResult(status == BluetoothGatt.GATT_SUCCESS,
                    status == BluetoothGatt.GATT_SUCCESS ? null : "status " + status);
            }
            drainWrites();
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (g != gatt || !NOTIFY_UUID.equals(ch.getUuid())) return;
            byte[] val = ch.getValue();
            if (val != null) emitNotify(val.clone());
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (g != gatt || !NOTIFY_UUID.equals(ch.getUuid())) return;
            if (value != null) emitNotify(value.clone());
        }
    };

    private void enableNotifyAndReady(BluetoothGatt g) {
        if (chNotify == null) {
            hasNotify = false;
            markReady();
            return;
        }
        try {
            g.setCharacteristicNotification(chNotify, true);
            BluetoothGattDescriptor cccd = chNotify.getDescriptor(CCCD_UUID);
            if (cccd == null) {
                hasNotify = true;
                markReady();
                return;
            }
            boolean started;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                started = g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    == android.bluetooth.BluetoothStatusCodes.SUCCESS;
            } else {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                started = g.writeDescriptor(cccd);
            }
            if (!started) {
                hasNotify = false;
                markReady();
            } else {
                main.postDelayed(() -> {
                    if (!ready && g == gatt) {
                        hasNotify = true;
                        markReady();
                    }
                }, 1200);
            }
        } catch (Exception e) {
            Log.w(TAG, "enableNotify failed", e);
            hasNotify = false;
            markReady();
        }
    }

    private void markReady() {
        ready = true;
        Log.i(TAG, "BLE Ready: " + currentName + " mtu=" + mtu + " notify=" + hasNotify);
        emitState("on", currentName, currentAddr, mtu, hasNotify, "");
    }

    private void scheduleReconnect() {
        int[] delays = {1000, 2000, 4000, 6000, 8000, 10000};
        if (reconnectAttempt >= delays.length) {
            Log.w(TAG, "Reconnect attempts exhausted");
            return;
        }
        int delay = delays[reconnectAttempt++];
        main.removeCallbacks(reconnectTask);
        main.postDelayed(reconnectTask, delay);
    }

    public void retryReconnectNow() {
        if (userDisc || ready || currentAddr == null || currentAddr.isEmpty()) return;
        reconnectAttempt = 0;
        main.removeCallbacks(reconnectTask);
        main.post(reconnectTask);
    }

    private void emitState(String state, String name, String addr, int curMtu, boolean acks, String reason) {
        Listener l = listener;
        if (l != null) {
            main.post(() -> l.onState(state, name != null ? name : "", addr != null ? addr : "", curMtu, acks, reason != null ? reason : ""));
        }
    }

    private void emitNotify(byte[] data) {
        Listener l = listener;
        if (l != null) {
            l.onNotify(data);
        }
    }
}
