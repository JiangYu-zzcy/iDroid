// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;

/**
 * In Dynamic Island mode, cover the phone's physical camera cutout with the same black as the
 * guest's island. The island itself is drawn by iOS at its own top inset; on phones whose camera
 * hole sits higher or has a different outline, painting a black rounded capsule over the cutout
 * makes the physical hole part of the island instead of a separate dot above it. This is an
 * ordinary Android overlay: it never touches the panel's display geometry or frames.
 */
final class IslandCover extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    IslandCover(Context context) {
        super(context);
        paint.setColor(Color.BLACK);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setWillNotDraw(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        WindowInsets insets = getRootWindowInsets();
        DisplayCutout cutout = insets == null ? null : insets.getDisplayCutout();
        if (cutout == null) return;
        float density = getResources().getDisplayMetrics().density;
        for (android.graphics.Rect r : cutout.getBoundingRects()) {
            if (r == null || r.isEmpty()) continue;
            // The bounding rect can reach the top edge; a capsule with semicircular ends keeps
            // the shape close to a camera hole while covering the whole cutout.
            float radius = Math.min(r.width(), r.height()) / 2f + density;
            canvas.drawRoundRect(r.left - density, r.top - density, r.right + density, r.bottom + density,
                    radius, radius, paint);
        }
    }
}
