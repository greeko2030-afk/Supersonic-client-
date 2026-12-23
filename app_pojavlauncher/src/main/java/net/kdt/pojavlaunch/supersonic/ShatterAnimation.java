package net.kdt.pojavlaunch.supersonic;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import net.kdt.pojavlaunch.prefs.LauncherPreferences;

/**
 * Shatter animation: the screen cracks and breaks into pieces that fly away, fall and fade.
 * It is shown when the launcher is closed (back button on the main screen), and the app closes
 * when it is finished.
 *
 * The animation uses the clock (SystemClock), not ValueAnimator, so it also plays on phones where the
 * animations are turned off in the Android settings.
 */
public final class ShatterAnimation {
    private static final String TAG = "ShatterAnimation";

    /** Preference key of the on/off switch (default: on). */
    public static final String PREF_KEY = "supersonic_shatter_exit";

    private static boolean sRunning = false;

    private ShatterAnimation() { }

    public static boolean isEnabled() {
        return LauncherPreferences.DEFAULT_PREF == null
                || LauncherPreferences.DEFAULT_PREF.getBoolean(PREF_KEY, true);
    }

    /**
     * Closes the activity with the shatter animation.
     *
     * @return true when the animation runs (or already runs) and the activity closes by itself
     *         when it is finished. false when the caller must close the activity as usual.
     */
    public static boolean closeWithShatter(final Activity activity) {
        if (sRunning) return true; // a second back press while the animation runs is ignored
        if (!isEnabled() || activity.isFinishing()) return false;
        try {
            View decor = activity.getWindow().getDecorView();
            int width = decor.getWidth();
            int height = decor.getHeight();
            if (width <= 0 || height <= 0) return false;

            // A picture of what the user sees now (smaller on big screens, to save memory)
            float scale = Math.min(1f, 1280f / Math.max(width, height));
            Bitmap picture = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
                    Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(picture);
            canvas.scale(scale, scale);
            decor.draw(canvas);

            ShatterView view = new ShatterView(activity, picture, scale, width, height, new Runnable() {
                @Override
                public void run() {
                    sRunning = false;
                    activity.finish();
                    activity.overridePendingTransition(0, 0);
                }
            });
            ((ViewGroup) decor).addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            sRunning = true;
            return true;
        } catch (Throwable t) {
            // For example a picture that cannot be drawn: just close the app without the animation
            Log.w(TAG, "Shatter animation is not possible", t);
            sRunning = false;
            return false;
        }
    }

    // ================================================================== the view

    private static final class ShatterView extends View {
        private final Bitmap picture;
        private final float pictureScale;
        private final ShatterShards shards;
        private final Runnable onFinished;

        private final Path[] shapes;      // every piece, around its own center
        private final Rect[] sources;     // the part of the picture of every piece
        private final RectF[] targets;    // where that part is drawn, around the center of the piece
        private final float[] edges;      // all edges of all pieces, for the cracks
        private final Paint picturePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint crackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint flashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF whole;
        private final float dp;

        private long startTime = -1;
        private boolean finished = false;

        ShatterView(Context context, Bitmap picture, float pictureScale, int width, int height, Runnable onFinished) {
            super(context);
            this.picture = picture;
            this.pictureScale = pictureScale;
            this.onFinished = onFinished;
            this.dp = context.getResources().getDisplayMetrics().density;
            this.shards = ShatterShards.generate(width, height, SystemClock.uptimeMillis());
            this.whole = new RectF(0, 0, width, height);
            setClickable(true); // touches during the animation do not reach the screen below

            int count = shards.count;
            shapes = new Path[count];
            sources = new Rect[count];
            targets = new RectF[count];
            edges = new float[count * 12];
            for (int i = 0; i < count; i++) {
                float x0 = shards.corners[i * 6], y0 = shards.corners[i * 6 + 1];
                float x1 = shards.corners[i * 6 + 2], y1 = shards.corners[i * 6 + 3];
                float x2 = shards.corners[i * 6 + 4], y2 = shards.corners[i * 6 + 5];
                float cx = shards.centerX[i], cy = shards.centerY[i];

                Path path = new Path();
                path.moveTo(x0 - cx, y0 - cy);
                path.lineTo(x1 - cx, y1 - cy);
                path.lineTo(x2 - cx, y2 - cy);
                path.close();
                shapes[i] = path;

                float left = Math.min(x0, Math.min(x1, x2)) - 1;
                float top = Math.min(y0, Math.min(y1, y2)) - 1;
                float right = Math.max(x0, Math.max(x1, x2)) + 1;
                float bottom = Math.max(y0, Math.max(y1, y2)) + 1;
                targets[i] = new RectF(left - cx, top - cy, right - cx, bottom - cy);
                sources[i] = new Rect(Math.max(0, (int) Math.floor(left * pictureScale)),
                        Math.max(0, (int) Math.floor(top * pictureScale)),
                        Math.min(picture.getWidth(), (int) Math.ceil(right * pictureScale)),
                        Math.min(picture.getHeight(), (int) Math.ceil(bottom * pictureScale)));

                edges[i * 12] = x0; edges[i * 12 + 1] = y0; edges[i * 12 + 2] = x1; edges[i * 12 + 3] = y1;
                edges[i * 12 + 4] = x1; edges[i * 12 + 5] = y1; edges[i * 12 + 6] = x2; edges[i * 12 + 7] = y2;
                edges[i * 12 + 8] = x2; edges[i * 12 + 9] = y2; edges[i * 12 + 10] = x0; edges[i * 12 + 11] = y0;
            }
            crackPaint.setColor(Color.WHITE);
            crackPaint.setStyle(Paint.Style.STROKE);
            crackPaint.setStrokeWidth(1.2f * dp);
            flashPaint.setColor(Color.WHITE);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (startTime < 0) startTime = SystemClock.uptimeMillis(); // starts with the first picture
            long elapsed = SystemClock.uptimeMillis() - startTime;

            canvas.drawColor(Color.BLACK);

            if (elapsed < ShatterShards.CRACK_MS) {
                drawCracks(canvas, elapsed);
            } else {
                drawPieces(canvas, elapsed);
            }

            if (elapsed >= shards.totalMs) {
                if (!finished) {
                    finished = true;
                    post(onFinished);
                }
                return;
            }
            postInvalidateOnAnimation();
        }

        /** The picture is still whole, cracks run out of the impact point. */
        private void drawCracks(Canvas canvas, long elapsed) {
            picturePaint.setAlpha(255);
            canvas.drawBitmap(picture, null, whole, picturePaint);

            float progress = elapsed / (float) ShatterShards.CRACK_MS;
            float radius = progress * shards.maxDistance * 1.05f;
            float radiusSquared = radius * radius;

            // Only the edges that the crack has reached
            crackPaint.setAlpha(190);
            for (int e = 0; e < edges.length; e += 4) {
                float mx = (edges[e] + edges[e + 2]) * 0.5f - shards.impactX;
                float my = (edges[e + 1] + edges[e + 3]) * 0.5f - shards.impactY;
                if (mx * mx + my * my <= radiusSquared) {
                    canvas.drawLine(edges[e], edges[e + 1], edges[e + 2], edges[e + 3], crackPaint);
                }
            }

            // A short white flash at the impact point
            if (elapsed < 140) {
                float fade = 1f - elapsed / 140f;
                flashPaint.setAlpha((int) (200 * fade));
                canvas.drawCircle(shards.impactX, shards.impactY, (30 + 60 * (1f - fade)) * dp, flashPaint);
            }
        }

        /** Every piece breaks away, falls, turns and fades. */
        private void drawPieces(Canvas canvas, long elapsed) {
            for (int i = 0; i < shards.count; i++) {
                float alpha = shards.alpha(i, elapsed);
                if (alpha <= 0f) continue;

                canvas.save();
                canvas.translate(shards.centerX[i] + shards.offsetX(i, elapsed),
                        shards.centerY[i] + shards.offsetY(i, elapsed));
                canvas.rotate((float) Math.toDegrees(shards.rotation(i, elapsed)));
                canvas.clipPath(shapes[i]);
                picturePaint.setAlpha((int) (255 * alpha));
                canvas.drawBitmap(picture, sources[i], targets[i], picturePaint);
                canvas.restore();

                // A piece that did not break away yet keeps its cracks
                if (shards.fallTime(i, elapsed) == 0f) {
                    crackPaint.setAlpha(190);
                    canvas.drawLines(edges, i * 12, 12, crackPaint);
                }
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            picture.recycle();
        }
    }
}
