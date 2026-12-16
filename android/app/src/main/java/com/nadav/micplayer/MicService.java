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
        boolean raw = "true".equals(am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED));
        int source = raw ? MediaRecorder.AudioSource.UNPROCESSED : MediaRecorder.AudioSource.VOICE_RECOGNITION;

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
                    .setBufferSizeInBytes(Math.max(minOut, frames * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();

            boolean fast = trk.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
            info = rate / 1000 + " kHz · " + frames + "-frame buffer · "
                    + (fast ? "fast audio path" : "standard audio path")
                    + (raw ? " · raw mic" : "");

            short[] buf = new short[frames];
            trk.play();
            rec.startRecording();
            running = true;

            while (go) {
                int n = rec.read(buf, 0, buf.length);
                if (n <= 0) continue;
                float g = gain;
                if (g != 1f) {
                    for (int i = 0; i < n; i++) {
                        int v = (int) (buf[i] * g);
                        buf[i] = (short) (v > 32767 ? 32767 : (v < -32768 ? -32768 : v));
                    }
                }
                // Non-blocking: if the output is behind, drop audio instead of letting the delay grow.
                trk.write(buf, 0, n, AudioTrack.WRITE_NON_BLOCKING);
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
