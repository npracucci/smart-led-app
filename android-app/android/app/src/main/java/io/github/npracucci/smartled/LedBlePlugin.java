package io.github.npracucci.smartled;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.view.WindowManager;

import androidx.core.content.ContextCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

@CapacitorPlugin(
    name = "LedBle",
    permissions = {
        @Permission(alias = "bleScan", strings = { Manifest.permission.BLUETOOTH_SCAN }),
        @Permission(alias = "bleConnect", strings = { Manifest.permission.BLUETOOTH_CONNECT }),
        @Permission(alias = "location", strings = { Manifest.permission.ACCESS_FINE_LOCATION }),
        @Permission(alias = "notifications", strings = { Manifest.permission.POST_NOTIFICATIONS }),
        @Permission(alias = "camera", strings = { Manifest.permission.CAMERA }),
        @Permission(alias = "microphone", strings = { Manifest.permission.RECORD_AUDIO })
    }
)
public class LedBlePlugin extends Plugin {
    private static final String TAG = "LedBlePlugin";

    private LedBleManager ble;
    private PluginCall pendingMicCall;

    @Override
    public void load() {
        ble = LedBleManager.getInstance(getContext());

        ble.setListener(new LedBleManager.Listener() {
            @Override
            public void onState(String state, String name, String address, int mtu, boolean acks, String reason) {
                JSObject o = new JSObject();
                o.put("state", state);
                o.put("name", name);
                o.put("address", address);
                o.put("mtu", mtu);
                o.put("acks", acks);
                o.put("reason", reason);
                notifyListeners("bleState", o, true);

                if ("on".equals(state)) {
                    LedBleService.startOrUpdate(getContext(), LedBleService.ACTION_UPDATE, "Connessa", null, null);
                } else if ("off".equals(state) && "user".equals(reason)) {
                    LedBleService.stopServiceSafe(getContext());
                }
            }

            @Override
            public void onNotify(byte[] data) {
                JSObject o = new JSObject();
                o.put("dataB64", Base64.encodeToString(data, Base64.NO_WRAP));
                notifyListeners("bleNotify", o, false);
            }
        });

        LedBleService.setEventListener(new LedBleService.ServiceEventListener() {
            @Override
            public void onAction(String action) {
                JSObject o = new JSObject();
                o.put("action", action);
                notifyListeners("bleAction", o, true);
            }

            @Override
            public void onTick(long ts) {
                JSObject o = new JSObject();
                o.put("ts", ts);
                notifyListeners("bleTick", o, false);
            }

            @Override
            public void onMicSpectrum(double[] s) {
                JSObject o = new JSObject();
                o.put("bass", s[0]);
                o.put("mid", s[1]);
                o.put("high", s[2]);
                JSArray bands = new JSArray();
                try {
                    for (int i = 3; i < s.length; i++) bands.put(s[i]);
                } catch (org.json.JSONException ignored) {}
                o.put("bands", bands);
                notifyListeners("micData", o, false);
            }

            @Override
            public void onMicError(String message) {
                JSObject o = new JSObject();
                o.put("error", message);
                notifyListeners("micData", o, false);
            }
        });

        // Check GitHub Pages for a newer index.html in background on every launch
        LiveWebUpdater.checkForUpdateAsync(getContext(), (updated, hash, message) -> {
            JSObject o = new JSObject();
            o.put("updated", updated);
            o.put("hash", hash != null && hash.length() >= 8 ? hash.substring(0, 8) : hash);
            o.put("message", message);
            notifyListeners("webUpdate", o, true);
        });
    }

    @PluginMethod
    public void isAvailable(PluginCall call) {
        JSObject o = new JSObject();
        o.put("available", ble.isAvailable());
        o.put("enabled", ble.isEnabled());
        o.put("sdkInt", Build.VERSION.SDK_INT);
        o.put("connected", ble.isConnected());
        o.put("name", ble.getCurrentName());
        o.put("address", ble.getCurrentAddress());
        o.put("mtu", ble.getMtu());
        o.put("acks", ble.hasNotify());
        call.resolve(o);
    }

    @PluginMethod
    public void getSavedDevice(PluginCall call) {
        JSObject o = new JSObject();
        o.put("address", ble.getSavedAddress());
        o.put("name", ble.getSavedName());
        call.resolve(o);
    }

    @PluginMethod
    public void ensurePermissions(PluginCall call) {
        boolean wantCamera = call.getBoolean("camera", false);
        boolean wantMic = call.getBoolean("microphone", false);

        List<String> aliases = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!hasPerm(Manifest.permission.BLUETOOTH_SCAN)) aliases.add("bleScan");
            if (!hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) aliases.add("bleConnect");
        } else {
            if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) aliases.add("location");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!hasPerm(Manifest.permission.POST_NOTIFICATIONS)) aliases.add("notifications");
        }
        if (wantCamera && !hasPerm(Manifest.permission.CAMERA)) aliases.add("camera");
        if (wantMic && !hasPerm(Manifest.permission.RECORD_AUDIO)) aliases.add("microphone");

        if (aliases.isEmpty()) {
            resolvePermissions(call);
            return;
        }
        requestPermissionForAliases(aliases.toArray(new String[0]), call, "onPermsResult");
    }

    @PermissionCallback
    private void onPermsResult(PluginCall call) {
        resolvePermissions(call);
    }

    private void resolvePermissions(PluginCall call) {
        boolean bleOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ? hasPerm(Manifest.permission.BLUETOOTH_SCAN) && hasPerm(Manifest.permission.BLUETOOTH_CONNECT)
            : hasPerm(Manifest.permission.ACCESS_FINE_LOCATION);
        JSObject o = new JSObject();
        o.put("ble", bleOk);
        o.put("notifications", Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasPerm(Manifest.permission.POST_NOTIFICATIONS));
        o.put("camera", hasPerm(Manifest.permission.CAMERA));
        o.put("microphone", hasPerm(Manifest.permission.RECORD_AUDIO));
        call.resolve(o);
    }

    @PluginMethod
    public void scanDevices(PluginCall call) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasPerm(Manifest.permission.BLUETOOTH_SCAN)) {
            requestPermissionForAliases(new String[]{"bleScan", "bleConnect"}, call, "onScanPerms");
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) {
            requestPermissionForAliases(new String[]{"location"}, call, "onScanPerms");
            return;
        }
        runScan(call);
    }

    @PermissionCallback
    private void onScanPerms(PluginCall call) {
        boolean ok = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ? hasPerm(Manifest.permission.BLUETOOTH_SCAN) && hasPerm(Manifest.permission.BLUETOOTH_CONNECT)
            : hasPerm(Manifest.permission.ACCESS_FINE_LOCATION);
        if (!ok) {
            call.reject("Permessi Bluetooth negati");
            return;
        }
        runScan(call);
    }

    private void runScan(PluginCall call) {
        long timeoutMs = call.getInt("timeoutMs", 4500);
        ble.scanDevices(timeoutMs, new LedBleManager.ScanListener() {
            @Override
            public void onComplete(List<LedBleManager.ScannedDevice> devices) {
                JSArray arr = new JSArray();
                for (LedBleManager.ScannedDevice d : devices) {
                    JSObject item = new JSObject();
                    item.put("name", d.name);
                    item.put("address", d.address);
                    item.put("rssi", d.rssi);
                    arr.put(item);
                }
                JSObject res = new JSObject();
                res.put("devices", arr);
                call.resolve(res);
            }

            @Override
            public void onError(String message) {
                call.reject(message);
            }
        });
    }

    @PluginMethod
    public void connect(PluginCall call) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
            call.reject("Permesso Bluetooth non concesso");
            return;
        }
        String address = call.getString("address", "");
        String name = call.getString("name", "");
        if (address == null || address.isEmpty()) {
            address = ble.getSavedAddress();
            name = ble.getSavedName();
        }
        if (address == null || address.isEmpty()) {
            call.reject("Nessun dispositivo specificato");
            return;
        }
        LedBleService.startOrUpdate(getContext(), LedBleService.ACTION_START, "Connessione…", false, 0);
        ble.connect(address, name);
        call.resolve();
    }

    @PluginMethod
    public void retryReconnect(PluginCall call) {
        ble.retryReconnectNow();
        call.resolve();
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        LedBleService.startOrUpdate(getContext(), LedBleService.ACTION_DISCONNECT, null, false, 0);
        call.resolve();
    }

    @PluginMethod
    public void writeCmd(PluginCall call) {
        String b64 = call.getString("dataB64", "");
        if (b64 == null || b64.isEmpty()) {
            call.reject("Dati vuoti");
            return;
        }
        byte[] data = Base64.decode(b64, Base64.DEFAULT);
        ble.writeCmd(data, (ok, err) -> {
            if (ok) call.resolve();
            else call.reject(err != null ? err : "Errore scrittura TX");
        });
    }

    @PluginMethod
    public void writeBulk(PluginCall call) {
        String b64 = call.getString("dataB64", "");
        if (b64 == null || b64.isEmpty()) {
            call.reject("Dati vuoti");
            return;
        }
        byte[] data = Base64.decode(b64, Base64.DEFAULT);
        ble.writeBulk(data, (ok, err) -> {
            if (ok) call.resolve();
            else call.reject(err != null ? err : "Errore scrittura BULK");
        });
    }

    @PluginMethod
    public void updateStatus(PluginCall call) {
        String text = call.getString("text");
        Boolean streaming = call.hasOption("streaming") ? call.getBoolean("streaming") : null;
        Integer tickMs = call.hasOption("tickMs") ? call.getInt("tickMs") : null;
        if (LedBleService.isRunning() || ble.isConnected() || Boolean.TRUE.equals(streaming)) {
            LedBleService.startOrUpdate(getContext(), LedBleService.ACTION_UPDATE, text, streaming, tickMs);
        }
        call.resolve();
    }

    @PluginMethod
    public void startMic(PluginCall call) {
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
            pendingMicCall = call;
            requestPermissionForAlias("microphone", call, "onMicPerm");
            return;
        }
        startMicService(call);
    }

    @PermissionCallback
    private void onMicPerm(PluginCall call) {
        if (getPermissionState("microphone") == PermissionState.GRANTED || hasPerm(Manifest.permission.RECORD_AUDIO)) {
            startMicService(call);
        } else {
            call.reject("Permesso microfono negato");
        }
        pendingMicCall = null;
    }

    private void startMicService(PluginCall call) {
        String text = call.getString("text", "Musica · Microfono attivo");
        LedBleService.startOrUpdate(getContext(), LedBleService.ACTION_START_MIC, text, true, 40);
        call.resolve();
    }

    @PluginMethod
    public void stopMic(PluginCall call) {
        if (LedBleService.isRunning()) {
            LedBleService.startOrUpdate(getContext(), LedBleService.ACTION_STOP_MIC, null, null, null);
        }
        call.resolve();
    }

    @PluginMethod
    public void setKeepScreenOn(PluginCall call) {
        boolean on = call.getBoolean("on", false);
        Activity act = getActivity();
        if (act != null) {
            act.runOnUiThread(() -> {
                if (on) act.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else act.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }
        call.resolve();
    }

    @PluginMethod
    public void checkWebUpdate(PluginCall call) {
        LiveWebUpdater.checkForUpdateAsync(getContext(), (updated, hash, message) -> {
            JSObject o = new JSObject();
            o.put("updated", updated);
            o.put("hash", hash != null && hash.length() >= 8 ? hash.substring(0, 8) : hash);
            o.put("message", message);
            call.resolve(o);
        });
    }

    @PluginMethod
    public void applyWebUpdate(PluginCall call) {
        File liveDir = LiveWebUpdater.getLiveDir(getContext());
        if (new File(liveDir, "index.html").exists()) {
            Activity act = getActivity();
            if (act != null) {
                act.runOnUiThread(() -> getBridge().setServerBasePath(liveDir.getAbsolutePath()));
            }
            call.resolve();
        } else {
            call.reject("Nessun aggiornamento pronto");
        }
    }

    @PluginMethod
    public void getAppInfo(PluginCall call) {
        String hash = LiveWebUpdater.getActiveHash(getContext());
        PowerManager pm = (PowerManager) getContext().getSystemService(android.content.Context.POWER_SERVICE);
        boolean ignoringBattery = pm != null && pm.isIgnoringBatteryOptimizations(getContext().getPackageName());
        JSObject o = new JSObject();
        o.put("webHash", hash != null && hash.length() >= 8 ? hash.substring(0, 8) : hash);
        o.put("ignoringBattery", ignoringBattery);
        o.put("sdkInt", Build.VERSION.SDK_INT);
        o.put("micActive", LedBleService.isMicActive());
        o.put("streaming", LedBleService.isStreamingActive());
        call.resolve(o);
    }

    @PluginMethod
    public void openBatterySettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.fromParts("package", getContext().getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            Log.e(TAG, "openBatterySettings failed", e);
            call.reject(e.getMessage());
        }
    }

    private boolean hasPerm(String p) {
        return ContextCompat.checkSelfPermission(getContext(), p) == PackageManager.PERMISSION_GRANTED;
    }
}
