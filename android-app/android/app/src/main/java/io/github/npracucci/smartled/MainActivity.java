package io.github.npracucci.smartled;

import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;

import com.getcapacitor.BridgeActivity;

import java.io.File;

public class MainActivity extends BridgeActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(LedBlePlugin.class);
        super.onCreate(savedInstanceState);

        // Serve latest downloaded index.html from GitHub Pages if available
        File liveDir = LiveWebUpdater.prepareActiveDir(this);
        if (liveDir != null && getBridge() != null) {
            getBridge().setServerBasePath(liveDir.getAbsolutePath());
        }

        if (getBridge() != null && getBridge().getWebView() != null) {
            WebSettings ws = getBridge().getWebView().getSettings();
            ws.setDomStorageEnabled(true);
            ws.setMediaPlaybackRequiresUserGesture(false);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        // Keep WebView JS timers alive while the LED Foreground Service is streaming
        if (LedBleService.isStreamingActive() && getBridge() != null) {
            WebView wv = getBridge().getWebView();
            if (wv != null) {
                wv.resumeTimers();
            }
        }
    }

    @Override
    public void onStop() {
        super.onStop();
        if (LedBleService.isStreamingActive() && getBridge() != null) {
            WebView wv = getBridge().getWebView();
            if (wv != null) {
                wv.resumeTimers();
            }
        }
    }
}
