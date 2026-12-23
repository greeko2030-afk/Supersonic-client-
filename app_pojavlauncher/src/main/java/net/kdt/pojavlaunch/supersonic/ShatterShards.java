package net.kdt.pojavlaunch.supersonic;

import java.util.Random;

/**
 * The pieces ("shards") of the shatter animation and how they move. No Android code here, so it
 * can be tested on a computer.
 *
 * The screen is cut into triangles: a grid whose inner points are moved a little at random, so the
 * pieces look like broken glass. Together the triangles cover the screen exactly (no gaps, no overlap).
 * Every triangle breaks away from an impact point, the closest ones first, then falls, turns and fades.
 *
 * Units: pixels and milliseconds. All numbers depend on the screen height, so it looks the same on every phone.
 */
final class ShatterShards {
    /** The screen shows cracks for this long, then the pieces fall. */
    static final long CRACK_MS = 280;
    /** The farthest piece starts falling this long after the closest one. */
    static final long WAVE_MS = 300;
    /** A piece starts to fade this long after it started falling... */
    static final long FADE_START_MS = 420;
    /** ...and is gone after this much time. */
    static final long FADE_MS = 560;

    final int count;
    final float width, height;
    final float impactX, impactY;
    final float maxDistance;

    /** Triangle corners in screen pixels: x0,y0,x1,y1,x2,y2 for every piece. */
    final float[] corners;
    final float[] centerX, centerY;
    final float[] delay;            // ms after CRACK_MS
    final float[] speedX, speedY;   // px per second
    final float[] spin;             // radians per second
    final float gravity;            // px per second squared

    /** Time when the whole animation is finished. */
    final long totalMs;

    private ShatterShards(int count, float width, float height, float impactX, float impactY, float maxDistance,
                          float gravity, long totalMs) {
        this.count = count;
        this.width = width;
        this.height = height;
        this.impactX = impactX;
        this.impactY = impactY;
        this.maxDistance = maxDistance;
        this.gravity = gravity;
        this.totalMs = totalMs;
        corners = new float[count * 6];
        centerX = new float[count];
        centerY = new float[count];
        delay = new float[count];
        speedX = new float[count];
        speedY = new float[count];
        spin = new float[count];
    }

    static ShatterShards generate(int width, int height, long seed) {
        Random random = new Random(seed);

        // About 200 triangles on any screen size
        float cell = (float) Math.sqrt((double) width * height / 100.0);
        int cols = Math.max(4, Math.round(width / cell));
        int rows = Math.max(4, Math.round(height / cell));
        float cellW = (float) width / cols;
        float cellH = (float) height / rows;

        // Grid points. Points on the border stay on the border, inner points are moved.
        float[][] px = new float[rows + 1][cols + 1];
        float[][] py = new float[rows + 1][cols + 1];
        for (int r = 0; r <= rows; r++) {
            for (int c = 0; c <= cols; c++) {
                float x = c * cellW;
                float y = r * cellH;
                if (c > 0 && c < cols) x += (random.nextFloat() - 0.5f) * cellW * 0.7f;
                if (r > 0 && r < rows) y += (random.nextFloat() - 0.5f) * cellH * 0.7f;
                px[r][c] = x;
                py[r][c] = y;
            }
        }

        float impactX = width * 0.5f + (random.nextFloat() - 0.5f) * width * 0.12f;
        float impactY = height * 0.45f + (random.nextFloat() - 0.5f) * height * 0.10f;
        float maxDistance = (float) Math.hypot(Math.max(impactX, width - impactX), Math.max(impactY, height - impactY));
        float scale = height / 720f; // every speed is made for a 720 px high screen
        float gravity = 2600f * scale;
        long total = CRACK_MS + WAVE_MS + 60 + FADE_START_MS + FADE_MS;

        ShatterShards shards = new ShatterShards(cols * rows * 2, width, height, impactX, impactY, maxDistance, gravity, total);
        int i = 0;
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                float x00 = px[r][c], y00 = py[r][c];
                float x10 = px[r][c + 1], y10 = py[r][c + 1];
                float x01 = px[r + 1][c], y01 = py[r + 1][c];
                float x11 = px[r + 1][c + 1], y11 = py[r + 1][c + 1];
                if (random.nextBoolean()) {
                    shards.set(i++, x00, y00, x10, y10, x11, y11, random, scale);
                    shards.set(i++, x00, y00, x11, y11, x01, y01, random, scale);
                } else {
                    shards.set(i++, x00, y00, x10, y10, x01, y01, random, scale);
                    shards.set(i++, x10, y10, x11, y11, x01, y01, random, scale);
                }
            }
        }
        return shards;
    }

    private void set(int i, float x0, float y0, float x1, float y1, float x2, float y2, Random random, float scale) {
        corners[i * 6] = x0;
        corners[i * 6 + 1] = y0;
        corners[i * 6 + 2] = x1;
        corners[i * 6 + 3] = y1;
        corners[i * 6 + 4] = x2;
        corners[i * 6 + 5] = y2;
        float cx = (x0 + x1 + x2) / 3f;
        float cy = (y0 + y1 + y2) / 3f;
        centerX[i] = cx;
        centerY[i] = cy;

        float dx = cx - impactX;
        float dy = cy - impactY;
        float distance = (float) Math.hypot(dx, dy);
        float near = distance / maxDistance; // 0 at the impact, 1 at the far corner

        delay[i] = near * WAVE_MS + random.nextFloat() * 60f;

        // Flies away from the impact point, with a little random turn, and a small jump up
        double angle = Math.atan2(dy, dx) + (random.nextFloat() - 0.5f) * 0.8f;
        float speed = (240f + random.nextFloat() * 520f) * scale * (1.15f - 0.5f * near);
        speedX[i] = (float) Math.cos(angle) * speed;
        speedY[i] = (float) Math.sin(angle) * speed - 260f * scale;
        spin[i] = (random.nextBoolean() ? 1 : -1) * (1.5f + random.nextFloat() * 6f);
    }

    /** Milliseconds since this piece started to fall (0 while it still sits in the picture). */
    float fallTime(int i, long elapsedMs) {
        return Math.max(0f, elapsedMs - CRACK_MS - delay[i]);
    }

    float offsetX(int i, long elapsedMs) {
        return speedX[i] * fallTime(i, elapsedMs) / 1000f;
    }

    float offsetY(int i, long elapsedMs) {
        float t = fallTime(i, elapsedMs) / 1000f;
        return speedY[i] * t + 0.5f * gravity * t * t;
    }

    float rotation(int i, long elapsedMs) {
        return spin[i] * fallTime(i, elapsedMs) / 1000f; // radians
    }

    /** 1 = fully visible, 0 = gone. */
    float alpha(int i, long elapsedMs) {
        float t = fallTime(i, elapsedMs);
        if (t <= FADE_START_MS) return 1f;
        return Math.max(0f, 1f - (t - FADE_START_MS) / FADE_MS);
    }

    float area(int i) {
        float x0 = corners[i * 6], y0 = corners[i * 6 + 1];
        float x1 = corners[i * 6 + 2], y1 = corners[i * 6 + 3];
        float x2 = corners[i * 6 + 4], y2 = corners[i * 6 + 5];
        return Math.abs((x1 - x0) * (y2 - y0) - (x2 - x0) * (y1 - y0)) / 2f;
    }
}
