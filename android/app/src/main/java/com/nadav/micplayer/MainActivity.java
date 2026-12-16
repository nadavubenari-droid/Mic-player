package com.nadav.micplayer;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

public class MainActivity extends Activity {

    private static final int BG = 0xFF0D1B1E, CARD = 0xFF15292D, ACC = 0xFF2EE6A8, DIM = 0xFF8FB3AE;

    private Button btn;
    private TextView status, volText;
    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); ui.postDelayed(this, 400); }
    };

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        prefs = getSharedPreferences("mic", MODE_PRIVATE);
        MicService.gain = prefs.getInt("vol", 100) / 100f;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(24), dp(48), dp(24), dp(24));

        TextView title = text("Mic Player", 30, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        TextView sub = text("Hear your mic live in your earphones", 15, DIM);
        sub.setPadding(0, dp(4), 0, dp(36));
        root.addView(sub);

        btn = new Button(this);
        btn.setTextSize(24);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setAllCaps(false);
        btn.setOnClickListener(v -> toggle());
        root.addView(btn, new LinearLayout.LayoutParams(dp(210), dp(210)));

        status = text("", 14, DIM);
        status.setPadding(0, dp(24), 0, dp(28));
        root.addView(status);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        GradientDrawable cbg = new GradientDrawable();
        cbg.setColor(CARD);
        cbg.setCornerRadius(dp(16));
        card.setBackground(cbg);

        volText = text("", 16, Color.WHITE);
        volText.setGravity(Gravity.START);
        card.addView(volText);
        SeekBar vol = new SeekBar(this);
        vol.setMax(2000);
        vol.setProgress(prefs.getInt("vol", 100));
        vol.setPadding(dp(8), dp(16), dp(8), dp(8));
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                MicService.gain = p / 100f;
                volText.setText("Volume  " + p + "%");
                prefs.edit().putInt("vol", p).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        volText.setText("Volume  " + vol.getProgress() + "%");
        card.addView(vol);

        MicService.rawMic = prefs.getBoolean("raw", false);
        android.widget.Switch raw = new android.widget.Switch(this);
        raw.setText("Raw mic (less processing, may be noisier)");
        raw.setTextColor(Color.WHITE);
        raw.setTextSize(15);
        raw.setPadding(0, dp(14), 0, 0);
        raw.setChecked(MicService.rawMic);
        raw.setOnCheckedChangeListener((s, on) -> {
            MicService.rawMic = on;
            prefs.edit().putBoolean("raw", on).apply();
            if (MicService.running) {
                stopService(new Intent(this, MicService.class));
                ui.postDelayed(() -> startForegroundService(new Intent(this, MicService.class)), 600);
            }
        });
        card.addView(raw);

        MicService.autoLevel = prefs.getBoolean("auto", true);
        android.widget.Switch auto = new android.widget.Switch(this);
        auto.setText("Auto loudness (boosts quiet sound automatically)");
        auto.setTextColor(Color.WHITE);
        auto.setTextSize(15);
        auto.setPadding(0, dp(14), 0, 0);
        auto.setChecked(MicService.autoLevel);
        auto.setOnCheckedChangeListener((s, on) -> {
            MicService.autoLevel = on;
            prefs.edit().putBoolean("auto", on).apply();
        });
        card.addView(auto);
        root.addView(card, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView note = text("Keeps running with the screen off. Stop it from here or from the notification. "
                + "Use earphones — the phone speaker will feed back.", 13, DIM);
        note.setPadding(0, dp(20), 0, 0);
        root.addView(note);

        setContentView(root);
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private void toggle() {
        if (MicService.running) {
            stopService(new Intent(this, MicService.class));
        } else {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                String[] perms = Build.VERSION.SDK_INT >= 33
                        ? new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}
                        : new String[]{Manifest.permission.RECORD_AUDIO};
                requestPermissions(perms, 1);
                return;
            }
            MicService.info = "Starting…";
            startForegroundService(new Intent(this, MicService.class));
        }
        ui.postDelayed(this::refresh, 150);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            toggle();
        } else {
            status.setText("Microphone permission is needed");
        }
    }

    private void refresh() {
        boolean on = MicService.running;
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(on ? ACC : CARD);
        bg.setStroke(dp(6), 0xFF1F3A3F);
        btn.setBackground(bg);
        btn.setTextColor(on ? 0xFF05231A : Color.WHITE);
        btn.setText(on ? "Stop" : "Start");
        String i = MicService.info;
        if (on) {
            int db = (int) Math.round(20 * Math.log10(Math.max(1e-5, MicService.level)));
            status.setText("Live · " + i + "\nMic level " + db + " dB");
        } else {
            status.setText(i.startsWith("Error") ? i : "Tap Start");
        }
    }

    @Override protected void onResume() { super.onResume(); ui.post(tick); }
    @Override protected void onPause() { super.onPause(); ui.removeCallbacks(tick); }
}
