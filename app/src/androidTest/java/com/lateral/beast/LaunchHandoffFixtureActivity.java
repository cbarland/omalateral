package com.lateral.beast;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.util.Log;
import android.view.Display;
import android.widget.TextView;

/** A standalone test APK fixture; it cannot depend on the host's Kotlin runtime. */
public class LaunchHandoffFixtureActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView label = new TextView(this);
        label.setText("Starting document");
        setContentView(label);
        label.postDelayed(() -> {
            if (isFinishing()) return;
            for (Display desktop : getSystemService(DisplayManager.class).getDisplays()) {
                if (!"Emulator 2D Display".equals(desktop.getName())) continue;
                Intent intent = new Intent(this, LaunchHandoffDocumentActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(desktop.getDisplayId()).toBundle());
                Log.i("StartupHandoffFixture", "replacement launched from display=" + getDisplay().getDisplayId());
                finish();
                return;
            }
        }, 1800L);
    }
}
