package io.github.npracucci.smartled;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Downloads updated index.html from GitHub Pages into filesDir/live-web/ so the app
 * updates automatically WITHOUT rebuilding/reinstalling the APK, while keeping 100%
 * offline reliability and rock-solid local Capacitor bridge injection.
 */
public class LiveWebUpdater {
    private static final String TAG = "LiveWebUpdater";
    private static final String REMOTE_URL = "https://npracucci.github.io/smart-led-app/index.html";
    private static final String PREFS = "live_web_updater";
    private static final String KEY_ACTIVE_HASH = "active_hash";
    private static final String KEY_BUNDLED_HASH = "bundled_hash";
    private static final String KEY_LAST_CHECK = "last_check";

    public interface Callback {
        void onResult(boolean updated, String hash, String message);
    }

    public static File getLiveDir(Context ctx) {
        return new File(ctx.getFilesDir(), "live-web");
    }

    /**
     * Returns the live-web directory to pass to bridge.setServerBasePath(...) if a valid
     * downloaded copy exists that is newer than the current APK's bundled index.html.
     */
    public static File prepareActiveDir(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String bundledHash = computeBundledHash(ctx);
        String savedBundled = prefs.getString(KEY_BUNDLED_HASH, "");
        File liveDir = getLiveDir(ctx);
        File liveIndex = new File(liveDir, "index.html");

        // If the APK itself was updated with a newer bundled index.html, drop stale OTA copy.
        if (!bundledHash.isEmpty() && !bundledHash.equals(savedBundled)) {
            if (liveDir.exists()) {
                deleteRecursive(liveDir);
            }
            prefs.edit()
                .putString(KEY_BUNDLED_HASH, bundledHash)
                .putString(KEY_ACTIVE_HASH, bundledHash)
                .apply();
            return null;
        }

        if (liveIndex.exists() && liveIndex.length() > 50_000) {
            return liveDir;
        }
        return null;
    }

    public static String getActiveHash(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getString(KEY_ACTIVE_HASH, computeBundledHash(ctx));
    }

    public static void checkForUpdateAsync(Context ctx, Callback cb) {
        new Thread(() -> checkForUpdate(ctx.getApplicationContext(), cb), "LiveWebUpdater").start();
    }

    private static void checkForUpdate(Context ctx, Callback cb) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(REMOTE_URL + "?t=" + System.currentTimeMillis());
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("Cache-Control", "no-cache");
            conn.setRequestProperty("Pragma", "no-cache");
            int code = conn.getResponseCode();
            if (code != 200) {
                if (cb != null) cb.onResult(false, getActiveHash(ctx), "HTTP " + code);
                return;
            }

            byte[] bytes = readAll(conn.getInputStream());
            if (bytes.length < 50_000) {
                if (cb != null) cb.onResult(false, getActiveHash(ctx), "Risposta troppo piccola");
                return;
            }
            String head = new String(bytes, 0, Math.min(200, bytes.length), StandardCharsets.UTF_8).toLowerCase();
            String tail = new String(bytes, Math.max(0, bytes.length - 200), Math.min(200, bytes.length), StandardCharsets.UTF_8).toLowerCase();
            if (!head.contains("<!doctype html>") || !tail.contains("</html>")) {
                if (cb != null) cb.onResult(false, getActiveHash(ctx), "HTML non valido");
                return;
            }

            String newHash = sha256(bytes);
            SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String currentHash = prefs.getString(KEY_ACTIVE_HASH, computeBundledHash(ctx));
            prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();

            if (newHash.equals(currentHash)) {
                if (cb != null) cb.onResult(false, newHash, "Già aggiornata");
                return;
            }

            File liveDir = getLiveDir(ctx);
            if (!liveDir.exists() && !liveDir.mkdirs()) {
                if (cb != null) cb.onResult(false, currentHash, "Impossibile creare cartella live-web");
                return;
            }

            copyAssetIfMissing(ctx, "public/manifest.webmanifest", new File(liveDir, "manifest.webmanifest"));
            copyAssetDirIfMissing(ctx, "public/icons", new File(liveDir, "icons"));

            File tmp = new File(liveDir, "index.html.tmp");
            File dst = new File(liveDir, "index.html");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(bytes);
                fos.getFD().sync();
            }
            if (dst.exists() && !dst.delete()) {
                Log.w(TAG, "Could not remove old live index.html before rename");
            }
            if (!tmp.renameTo(dst)) {
                try (FileOutputStream fos = new FileOutputStream(dst)) {
                    fos.write(bytes);
                }
                tmp.delete();
            }

            prefs.edit()
                .putString(KEY_ACTIVE_HASH, newHash)
                .putString(KEY_BUNDLED_HASH, computeBundledHash(ctx))
                .apply();

            Log.i(TAG, "Downloaded new live web version: " + newHash.substring(0, 8));
            if (cb != null) cb.onResult(true, newHash, "Aggiornamento scaricato");
        } catch (Exception e) {
            Log.w(TAG, "Update check failed: " + e.getMessage());
            if (cb != null) cb.onResult(false, getActiveHash(ctx), e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static void resetToBundled(Context ctx) {
        File liveDir = getLiveDir(ctx);
        if (liveDir.exists()) deleteRecursive(liveDir);
        String bh = computeBundledHash(ctx);
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE_HASH, bh)
            .putString(KEY_BUNDLED_HASH, bh)
            .apply();
    }

    private static String computeBundledHash(Context ctx) {
        try (InputStream is = ctx.getAssets().open("public/index.html")) {
            return sha256(readAll(is));
        } catch (Exception e) {
            return "";
        }
    }

    private static void copyAssetIfMissing(Context ctx, String assetPath, File dst) {
        if (dst.exists()) return;
        try (InputStream is = ctx.getAssets().open(assetPath);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
        } catch (Exception e) {
            Log.w(TAG, "Asset copy failed: " + assetPath, e);
        }
    }

    private static void copyAssetDirIfMissing(Context ctx, String assetDir, File dstDir) {
        if (!dstDir.exists()) dstDir.mkdirs();
        try {
            AssetManager am = ctx.getAssets();
            String[] items = am.list(assetDir);
            if (items == null) return;
            for (String name : items) {
                copyAssetIfMissing(ctx, assetDir + "/" + name, new File(dstDir, name));
            }
        } catch (Exception e) {
            Log.w(TAG, "Asset dir copy failed: " + assetDir, e);
        }
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] d = md.digest(data);
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }
}
