package com.mindtravel.reduction.mikaqa;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class NotesActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(32, 56, 32, 28);
        TextView title = new TextView(this);
        title.setText("QA Notes");
        title.setTextSize(28);
        EditText note = new EditText(this);
        note.setSingleLine(true);
        note.setHint("Test note");
        Button save = new Button(this);
        save.setText("Save note");
        TextView saved = new TextView(this);
        String current = getPreferences(MODE_PRIVATE).getString("saved_note","");
        saved.setText(current.isEmpty() ? "No saved note" : "Saved: " + current);
        save.setOnClickListener(v -> {
            String value = note.getText().toString();
            if (getPreferences(MODE_PRIVATE).edit().putString("saved_note", value).commit()) {
                saved.setText("Saved: " + value);
            }
        });
        page.addView(title); page.addView(note); page.addView(save); page.addView(saved);
        setContentView(page);
    }
}
