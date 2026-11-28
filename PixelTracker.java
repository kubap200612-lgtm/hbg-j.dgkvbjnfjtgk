package pl.creators.autokuznia;

import java.nio.ByteBuffer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/**
 * Wykrywa panel Kuźni i wskaźnik bezpośrednio z obrazu (pikseli) na końcu każdej klatki.
 *
 * Panel: pomarańczowa pozioma linia pod nagłówkiem "KUŹNIA", wyśrodkowana na ekranie,
 * pod nią rząd 9 slotów; pod środkowym slotem pomarańczowe strzałki (cel).
 * Wskaźnik w ruchu: biała pionowa kreska na całą wysokość rzędu.
 * Wskaźnik zatrzymany: ta sama kreska, ale kolorowa (zielona / pomarańczowa / ...).
 * Wyniki trafiają do {@link AimController}.
 */
public final class PixelTracker {

    // --- panel ---
    private boolean panelFound = false;
    private int lineY;
    private int panelLeft;
    private int panelRight;
    private long panelCheckedNs = 0L;
    private long panelSeenNs = 0L;

    // --- ostatni odczyt (px framebuffera względem środka, NaN = brak) ---
    private float lastWhite = Float.NaN;
    private float lastStopped = Float.NaN;

    private ByteBuffer buf = BufferUtils.createByteBuffer(4 * 4096);

    public boolean panelFound() { return panelFound; }
    public long panelSeenNs() { return panelSeenNs; }
    public float lastWhite() { return lastWhite; }
    public float lastStopped() { return lastStopped; }
    public String panelInfo() {
        return panelFound ? ("y=" + lineY + " x=" + panelLeft + ".." + panelRight) : "nie znaleziono";
    }

    public void reset() {
        panelFound = false;
        lastWhite = Float.NaN;
        lastStopped = Float.NaN;
    }

    // ------------------------------------------------------------------------------------
    // Wołane na końcu GameRenderer.render (wątek renderowania, po narysowaniu GUI)
    // ------------------------------------------------------------------------------------

    public void onFrameEnd(MinecraftClient mc) {
        if (mc.player == null || mc.world == null) return;
        if (!AutoKuzniaClient.shouldScan()) {
            if (panelFound) { reset(); AutoKuzniaClient.AIM.reset(); }
            return;
        }

        Framebuffer fb = mc.getFramebuffer();
        if (fb == null) return;
        int W = fb.textureWidth;
        int H = fb.textureHeight;
        if (W < 100 || H < 100) return;

        int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int packBuf = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        try {
            if (packBuf != 0) GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fb.fbo);
            GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
            GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, 0);

            long now = System.nanoTime();
            if (!panelFound || now - panelCheckedNs > 500_000_000L) {
                panelCheckedNs = now;
                if (locatePanel(W, H)) {
                    panelSeenNs = now;
                } else if (panelFound && now - panelSeenNs > 1_500_000_000L) {
                    reset();
                    AutoKuzniaClient.AIM.reset();
                }
            }
            if (panelFound) scanPointer(W, H, now);
        } catch (Throwable t) {
            AutoKuzniaClient.LOGGER.warn("[AutoKuznia] Błąd odczytu pikseli", t);
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
            if (packBuf != 0) GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, packBuf);
        }
    }

    // ------------------------------------------------------------------------------------

    private static boolean isOrange(int r, int g, int b) {
        return r > 190 && g > 100 && g < 210 && b < 110 && r - b > 110 && r - g > 25;
    }

    private static boolean isWhite(int r, int g, int b) {
        int mn = Math.min(r, Math.min(g, b));
        int mx = Math.max(r, Math.max(g, b));
        return mn > 195 && mx - mn < 45;
    }

    private static boolean isBrightColor(int r, int g, int b) {
        int mn = Math.min(r, Math.min(g, b));
        int mx = Math.max(r, Math.max(g, b));
        return mx > 150 && mx - mn > 70;
    }

    private ByteBuffer ensure(int pixels) {
        int bytes = pixels * 4;
        if (buf.capacity() < bytes) buf = BufferUtils.createByteBuffer(bytes);
        buf.clear();
        return buf;
    }

    /** Czyta prostokąt; (x, yTop) w układzie od góry ekranu. Wiersz 0 bufora = dolny wiersz prostokąta. */
    private ByteBuffer read(int x, int yTop, int w, int h, int H) {
        ByteBuffer b = ensure(w * h);
        GL11.glReadPixels(x, H - yTop - h, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, b);
        return b;
    }

    private boolean locatePanel(int W, int H) {
        int cx = W / 2;
        int maxY = (int) (H * 0.65f);
        ByteBuffer col = read(cx - 1, 0, 3, maxY, H);
        boolean[] orangeRows = new boolean[maxY];
        for (int y = 0; y < maxY; y++) {
            for (int dx = 0; dx < 3; dx++) {
                int i = ((maxY - 1 - y) * 3 + dx) * 4;
                if (isOrange(col.get(i) & 255, col.get(i + 1) & 255, col.get(i + 2) & 255)) { orangeRows[y] = true; break; }
            }
        }
        for (int y = 0; y < maxY; y++) {
            if (orangeRows[y] && checkLine(W, H, y)) return true;
        }
        return false;
    }

    /** Sprawdza, czy w wierszu y jest pomarańczowa linia panelu wyśrodkowana na ekranie. */
    private boolean checkLine(int W, int H, int y) {
        int cx = W / 2;
        ByteBuffer row = read(0, y, W, 1, H);
        int left = cx, right = cx, gap = 0;
        for (int x = cx; x >= 0; x--) {
            int i = x * 4;
            if (isOrange(row.get(i) & 255, row.get(i + 1) & 255, row.get(i + 2) & 255)) { left = x; gap = 0; }
            else if (++gap > 4) break;
        }
        gap = 0;
        for (int x = cx; x < W; x++) {
            int i = x * 4;
            if (isOrange(row.get(i) & 255, row.get(i + 1) & 255, row.get(i + 2) & 255)) { right = x; gap = 0; }
            else if (++gap > 4) break;
        }
        if (right - left < 80) return false;
        int half = Math.min(cx - left, right - cx);
        if (half < 40) return false;
        int pw = half * 2;

        // weryfikacja: dolne strzałki celu pod środkowym slotem
        int y0 = y + (int) (pw * 0.08f);
        int y1 = Math.min(H - 1, y + (int) (pw * 0.16f));
        if (y1 <= y0) return false;
        ByteBuffer col = read(cx - 2, y0, 5, y1 - y0, H);
        boolean marker = false;
        for (int i = 0; i < 5 * (y1 - y0) && !marker; i++) {
            int o = i * 4;
            marker = isOrange(col.get(o) & 255, col.get(o + 1) & 255, col.get(o + 2) & 255);
        }
        if (!marker) return false;

        panelFound = true;
        lineY = y;
        panelLeft = cx - half;
        panelRight = cx + half;
        return true;
    }

    private void scanPointer(int W, int H, long now) {
        int pw = panelRight - panelLeft;
        int y0 = lineY + 3;
        int y1 = lineY + (int) (pw * 0.125f);
        int h = y1 - y0;
        if (h < 6) return;
        int x0 = Math.max(0, panelLeft);
        int w = Math.min(W, panelRight) - x0;
        if (w < 10) return;

        ByteBuffer b = read(x0, y0, w, h, H);
        int needWhite = (int) Math.ceil(h * 0.6f);
        int needColor = (int) Math.ceil(h * 0.8f);
        int maxWidth = Math.max(3, (int) (pw * 0.035f));
        float target = (panelLeft + panelRight) / 2f + KuzniaConfig.targetOffsetPx * guiScale();

        float white = Float.NaN, stopped = Float.NaN;
        int wStart = -1, sStart = -1;
        for (int x = 0; x <= w; x++) {
            boolean isW = false, isS = false;
            if (x < w) {
                int cw = 0, cc = 0;
                for (int r = 0; r < h; r++) {
                    int i = (r * w + x) * 4;
                    int rr = b.get(i) & 255, gg = b.get(i + 1) & 255, bb = b.get(i + 2) & 255;
                    if (isWhite(rr, gg, bb)) { cw++; cc++; }
                    else if (isBrightColor(rr, gg, bb)) cc++;
                }
                isW = cw >= needWhite;
                isS = cc >= needColor && cw < h / 2;
            }
            if (isW) { if (wStart < 0) wStart = x; }
            else if (wStart >= 0) {
                if (x - wStart <= maxWidth && Float.isNaN(white)) white = x0 + (wStart + x - 1) / 2f - target;
                wStart = -1;
            }
            if (isS) { if (sStart < 0) sStart = x; }
            else if (sStart >= 0) {
                if (x - sStart <= maxWidth && Float.isNaN(stopped)) stopped = x0 + (sStart + x - 1) / 2f - target;
                sStart = -1;
            }
        }
        if (!Float.isNaN(white) || !Float.isNaN(stopped)) panelSeenNs = now;
        lastWhite = white;
        lastStopped = stopped;
        AutoKuzniaClient.AIM.onFrame(now / 1_000_000.0, white, stopped, pw);
    }

    public static float guiScale() {
        return (float) MinecraftClient.getInstance().getWindow().getScaleFactor();
    }
}
