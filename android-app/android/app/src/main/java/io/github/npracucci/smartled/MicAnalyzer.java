package io.github.npracucci.smartled;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

/**
 * Native AudioRecord + 512-point radix-2 FFT analyzer.
 * Runs inside LedBleService (with FOREGROUND_SERVICE_TYPE_MICROPHONE) so music-reactive
 * LED modes keep receiving live audio even when the Pixel 9 screen is locked.
 */
public class MicAnalyzer {
    private static final String TAG = "MicAnalyzer";
    private static final int FFT_SIZE = 512;
    private static final int BINS = FFT_SIZE / 2;
    private static final int[][] BAND_RANGES = {
        {0, 1}, {1, 2}, {2, 3}, {3, 5},
        {5, 7}, {7, 10}, {10, 13}, {13, 17},
        {17, 22}, {22, 28}, {28, 35}, {35, 44},
        {44, 55}, {55, 68}, {68, 85}, {85, 105}
    };

    public interface Listener {
        void onSpectrum(double[] bins256Byte);
        void onError(String message);
    }

    private final Listener listener;
    private volatile boolean running = false;
    private Thread thread;
    private AudioRecord recorder;

    private final double[] hann = new double[FFT_SIZE];
    private final double[] smoothed = new double[BINS];

    public MicAnalyzer(Listener listener) {
        this.listener = listener;
        for (int i = 0; i < FFT_SIZE; i++) {
            hann[i] = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (FFT_SIZE - 1)));
        }
    }

    public boolean isRunning() {
        return running;
    }

    @SuppressLint("MissingPermission")
    public synchronized boolean start() {
        if (running) return true;

        int sampleRate = 44100;
        int minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuf <= 0) {
            sampleRate = 16000;
            minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            );
        }
        if (minBuf <= 0) {
            listener.onError("AudioRecord non supportato");
            return false;
        }

        int bufSize = Math.max(minBuf, FFT_SIZE * 4);
        try {
            recorder = new AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            );
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                recorder.release();
                recorder = null;
                listener.onError("Inizializzazione microfono fallita");
                return false;
            }
            recorder.startRecording();
        } catch (Exception e) {
            Log.e(TAG, "AudioRecord start error", e);
            if (recorder != null) {
                try { recorder.release(); } catch (Exception ignored) {}
                recorder = null;
            }
            listener.onError(e.getMessage() != null ? e.getMessage() : "Permesso microfono negato");
            return false;
        }

        running = true;
        thread = new Thread(this::loop, "LedMicFFT");
        thread.setPriority(Thread.NORM_PRIORITY + 1);
        thread.start();
        return true;
    }

    public synchronized void stop() {
        running = false;
        AudioRecord r = recorder;
        recorder = null;
        if (r != null) {
            try { r.stop(); } catch (Exception ignored) {}
            try { r.release(); } catch (Exception ignored) {}
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
        for (int i = 0; i < BINS; i++) smoothed[i] = 0;
    }

    private void loop() {
        short[] pcm = new short[FFT_SIZE];
        double[] re = new double[FFT_SIZE];
        double[] im = new double[FFT_SIZE];
        double[] out = new double[16 + 3]; // bass, mid, high + 16 bands (0..1 un-gained)
        long lastEmit = 0;

        while (running) {
            AudioRecord r = recorder;
            if (r == null) break;
            int read = r.read(pcm, 0, FFT_SIZE);
            if (read <= 0) {
                if (!running) break;
                try { Thread.sleep(10); } catch (InterruptedException e) { break; }
                continue;
            }

            double dc = 0;
            for (int i = 0; i < read; i++) dc += pcm[i];
            dc /= Math.max(1, read);

            for (int i = 0; i < FFT_SIZE; i++) {
                double s = i < read ? (pcm[i] - dc) / 32768.0 : 0.0;
                re[i] = s * hann[i];
                im[i] = 0.0;
            }

            fft(re, im);

            double scale = 1.0 / (FFT_SIZE * 0.25);
            for (int i = 0; i < BINS; i++) {
                double mag = Math.hypot(re[i], im[i]) * scale;
                // Match Web Audio AnalyserNode log-dB mapping (-100..-30 dB -> 0..255)
                double db = 20.0 * Math.log10(Math.max(mag, 1e-6));
                double norm = (db + 90.0) / 62.0;
                norm = Math.max(0.0, Math.min(1.0, norm));
                smoothed[i] = smoothed[i] * 0.68 + norm * 0.32;
            }

            long now = System.currentTimeMillis();
            if (now - lastEmit >= 38) {
                lastEmit = now;
                out[0] = avgRange(0, 5);
                out[1] = avgRange(5, 23);
                out[2] = avgRange(23, 90);
                for (int i = 0; i < 16; i++) {
                    out[3 + i] = avgRange(BAND_RANGES[i][0], BAND_RANGES[i][1]);
                }
                listener.onSpectrum(out);
            }
        }
    }

    private double avgRange(int a, int b) {
        double sum = 0;
        int end = Math.min(b, BINS);
        for (int i = a; i < end; i++) sum += smoothed[i];
        return sum / Math.max(1, end - a);
    }

    private static void fft(double[] re, double[] im) {
        int n = re.length;
        int j = 0;
        for (int i = 0; i < n; i++) {
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
            int m = n >> 1;
            while (m >= 1 && j >= m) {
                j -= m;
                m >>= 1;
            }
            j += m;
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            double wlenRe = Math.cos(ang);
            double wlenIm = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double wRe = 1.0, wIm = 0.0;
                int half = len >> 1;
                for (int k = 0; k < half; k++) {
                    int u = i + k;
                    int v = u + half;
                    double vRe = re[v] * wRe - im[v] * wIm;
                    double vIm = re[v] * wIm + im[v] * wRe;
                    re[v] = re[u] - vRe;
                    im[v] = im[u] - vIm;
                    re[u] += vRe;
                    im[u] += vIm;
                    double nRe = wRe * wlenRe - wIm * wlenIm;
                    wIm = wRe * wlenIm + wIm * wlenRe;
                    wRe = nRe;
                }
            }
        }
    }
}
