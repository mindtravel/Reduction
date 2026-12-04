package com.mindtravel.reduction.platform.android;

import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.View;

/** Standalone test APK activity with known pixels. It needs no target-app classes or accounts. */
public final class PetCapturePatternActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(new View(this) {
            private final Paint paint = new Paint();
            private final int[] colors = { Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW };

            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                for (int i = 0; i < colors.length; i++) {
                    float x = (i % 2) * getWidth() / 2f;
                    float y = (i / 2) * getHeight() / 2f;
                    paint.setColor(colors[i]);
                    canvas.drawRect(x, y, x + getWidth() / 2f, y + getHeight() / 2f, paint);
                }
            }
        });
    }
}
