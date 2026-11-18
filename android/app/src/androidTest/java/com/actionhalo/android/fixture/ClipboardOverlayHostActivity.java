package com.actionhalo.android.fixture;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.widget.Button;

/** Test APK, different UID from the service. Only writes this fixed synthetic clip. */
public final class ClipboardOverlayHostActivity extends Activity {
    public static final String SAMPLE = "只复制所选：你好 🌍 café e\u0301 & こんにちは\n第二行 👨‍👩‍👧‍👦";
    public static final String READY = "Copy fixed overlay fixture";
    public static final String SEEDED = "Clipboard overlay fixture seeded";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Button status = new Button(this);
        status.setText(READY);
        status.setTextSize(22);
        status.setPadding(24, 80, 24, 24);
        status.setOnClickListener(view -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Fixed overlay fixture", SAMPLE));
            status.setText(SEEDED);
            status.setOnClickListener(null);
        });
        setContentView(status);
    }
}
