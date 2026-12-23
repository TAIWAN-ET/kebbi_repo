package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

import com.taiwanet.kebbi.solo.FaceTrack;
import com.taiwanet.kebbi.solo.PoseFrame;

import java.util.Locale;

/** 鏡頭測試的畫面：影像、骨架、五種表情分數。 */
final class VisionView extends View {

    private static final int[][] BONES = {{5, 7}, {7, 9}, {6, 8}, {8, 10}, {5, 6}, {5, 11}, {6, 12}, {11, 12},
            {11, 13}, {13, 15}, {12, 14}, {14, 16}};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private VisionTest.View now;

    VisionView(Context context) {
        super(context);
        setBackgroundColor(Color.BLACK);
    }

    void show(VisionTest.View v) {
        now = v;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (now == null) {
            return;
        }
        float side = Math.min(getWidth(), getHeight()), k = side / now.image.getWidth() * now.scale;
        c.drawBitmap(now.image, null, new RectF(0, 0, side, side), null);
        paint.setColor(Color.GREEN);
        paint.setStrokeWidth(6);
        PoseFrame p = now.pose;
        for (int[] b : BONES) {
            if (Math.min(p.score[b[0]], p.score[b[1]]) > 0.25f) {
                c.drawLine((p.x[b[0]] - now.left) * k, (p.y[b[0]] - now.top) * k,
                        (p.x[b[1]] - now.left) * k, (p.y[b[1]] - now.top) * k, paint);
            }
        }
        paint.setTextSize(side / 18);
        int best = now.scores == null ? -1 : FaceTrack.best(now.scores);
        for (int i = 0; now.scores != null && i < now.scores.length; i++) {
            paint.setColor(i == best ? Color.YELLOW : Color.LTGRAY);
            c.drawText(String.format(Locale.US, "%s %.2f", FaceTrack.NAMES[i], now.scores[i]), side + 16, side / 12 * (i + 1.5f), paint);
        }
    }
}
