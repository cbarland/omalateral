package com.lateral.beast;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

public class LaunchHandoffDocumentActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView label = new TextView(this);
        label.setText("Replacement document");
        setContentView(label);
    }
}
