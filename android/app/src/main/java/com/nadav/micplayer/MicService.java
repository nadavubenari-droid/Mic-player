package com.nadav.micplayer;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;

/** Runs the mic → earphones loop in the background, so it keeps going with the screen off. */
public class MicService extends Service implements Runnable {

    static final String ACTION_STOP = "stop";
    static final String CHANNEL = "live";

    static volatile boolean running = false;
    static volatile float gain = 1f;
    static volatile String info = "";
    static volatile boolean rawMic = false;
    static volatile boolean autoLevel = true;
    static volatile float level = 0f;

    private Thread thread;
    private volatile boolean go;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Live mic", NotificationManager.IMPORTANCE_LOW));

        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, MicService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Mic Player is live")
                .setContentText("Your mic is playing in your earphones")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder((android.graphics.drawable.Icon) null, "Stop", stop).build())
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(1, n);
        }

        if (thread == null) {
            go = true;
            thread = new Thread(this, "mic-loop");
            thread.start();
        }
        return START_NOT_STICKY;
    }

    private static int prop(AudioManager am, String key, int def) {
        try {
            String v = am.getProperty(key);
            return v == null ? def : Integer.parseInt(v);
        } catch (Exception e) {
            return def;
        }
    }

    @SuppressLint("MissingPermission")
    @Override
    public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioManager am = getSystemService(AudioManager.class);
        int rate = prop(am, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE, 48000);
        int frames = prop(am, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER, 256);
        boolean hasRaw = "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        boolean raw = rawMic;
        int source = !raw ? MediaRecorder.AudioSource.MIC
                : (hasRaw ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION);

        int minIn = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int minOut = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);

        AudioRecord rec = null;
        AudioTrack trk = null;
        try {
            rec = new AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minIn, frames * 4))
                    .build();

            trk = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(minOut, frames * 2 * 16))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();

            boolean fast = trk.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
            String base = rate / 1000 + " kHz · " + (fast ? "fast path" : "standard path")
                    + (raw ? " · raw mic" : "");

            // Start with the smallest output buffer and grow it only when the sound
            // actually breaks up (underrun). This keeps the delay as low as the phone allows
            // without crackling.
            int capacity = trk.getBufferCapacityInFrames();
            int size = Math.min(capacity, frames * 2);
            trk.setBufferSizeInFrames(size);
            int underruns = 0;
            float env = 0.01f, agc = 1f;
            float release = (float) Math.exp(-frames / (rate * 1.5));

            short[] buf = new short[frames];
            trk.play();
            rec.startRecording();
            running = true;
            info = base + " · " + (size * 1000 / rate) + " ms buffer";

            while (go) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;
                // Input level (peak) for the meter and for auto loudness.
                float peak = 1e-5f;
                for (int i = 0; i < n; i++) {
                    float a = Math.abs(buf[i]) / 32768f;
                    if (a > peak) peak = a;
                }
                env = Math.max(peak, env * release);
                level = env;
                float g = gain;
                if (autoLevel) {
                    // Aim for loud peaks around 60% of full scale, up to 60x boost.
                    float target = Math.max(1f, Math.min(60f, 0.6f / env));
                    agc = target < agc ? target : agc + (target - agc) * 0.02f;
                    g *= agc;
                }
                if (g != 1f) {
                    // Boost, then a soft limiter: quiet sounds are raised as-is, loud peaks are
                    // rounded off smoothly instead of crackling.
                    for (int i = 0; i < n; i++) {
                        double x = buf[i] * g / 32768.0;
                        double a = Math.abs(x);
                        if (a > 0.7) {
                            double y = 0.7 + 0.3 * Math.tanh((a - 0.7) / 0.3);
                            x = x < 0 ? -y : y;
                        }
                        buf[i] = (short) (x * 32767);
                    }
                }
                trk.write(buf, 0, n);

                int u = trk.getUnderrunCount();
                if (u > underruns) {
                    underruns = u;
                    if (size < capacity) {
                        size = trk.setBufferSizeInFrames(Math.min(capacity, size + frames));
                        info = base + " · " + (size * 1000 / rate) + " ms buffer";
                    }
                }
            }
        } catch (Exception e) {
            info = "Error: " + e.getMessage();
        } finally {
            if (rec != null) { try { rec.stop(); } catch (Exception ignored) {} rec.release(); }
            if (trk != null) { try { trk.stop(); } catch (Exception ignored) {} trk.release(); }
            running = false;
            if (go) stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        go = false;
        if (thread != null) {
            try { thread.join(500); } catch (InterruptedException ignored) {}
            thread = null;
        }
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
