package dev.idroid.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** A small iOS home-indicator above Android's own gesture area: a swipe up on it sends the
 *  guest's bottom-edge home gesture even where Android would otherwise take the touch. */
final class HomeSwipeView extends View {
    private final PanelView panel;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float downY;

    HomeSwipeView(Context c, PanelView panel) {
        super(c);
        this.panel = panel;
        setClickable(true);
        paint.setColor(0x66FFFFFF);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth() * 0.56f, h = dp(4);
        canvas.drawRoundRect((getWidth() - w) / 2f, (getHeight() - h) / 2f,
                (getWidth() + w) / 2f, (getHeight() + h) / 2f, h / 2f, h / 2f, paint);
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = e.getY();
                return true;
            case MotionEvent.ACTION_UP:
                if (downY - e.getY() > dp(14)) panel.homeSwipe();
                return true;
            case MotionEvent.ACTION_CANCEL:
                return true;
            default:
                return true;
        }
    }
}
