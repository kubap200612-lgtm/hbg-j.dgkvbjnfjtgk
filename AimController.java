package pl.creators.autokuznia;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.network.packet.c2s.play.PlayerInputC2SPacket;
import net.minecraft.util.PlayerInput;

/**
 * Celowanie:
 * 1. Wskaźnik musi zrobić jeden pełny przelot (krawędź → krawędź). Z tego przelotu liczymy
 *    prędkość metodą najmniejszych kwadratów, co uśrednia nierówne skoki z serwera.
 * 2. W kolejnym przelocie, ze znaną prędkością, dopasowujemy fazę do wszystkich próbek
 *    i wyliczamy dokładny moment przejścia przez środek.
 * 3. Spacja idzie pakietem w dokładnie wyliczonym momencie (osobny wątek, ~1 ms), a nie co tick.
 * 4. Po zatrzymaniu odczytujemy, gdzie wskaźnik stanął, i poprawiamy wyprzedzenie (autokalibracja).
 *
 * Wszystkie czasy w ms (double), pozycje w px framebuffera względem środka paska.
 */
public final class AimController {

    private static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "AutoKuznia-aim");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        return t;
    });

    // --- ruch (wątek renderowania) ---
    private final List<double[]> seg = new ArrayList<>(); // {t, x} w bieżącym przelocie
    private int dir = 0;
    private double lastX = Double.NaN;
    private double lastChange = 0, lastSeen = 0;
    private double vPass = 0;        // |prędkość| z pełnego przelotu, px/ms
    private boolean passKnown = false;
    private int passes = 0;

    // --- strzał ---
    private volatile boolean scheduled = false;
    private boolean firedThisRound = false;
    private volatile double sentAt = 0;
    private double fireV = 0;        // prędkość ze znakiem w chwili strzału

    // --- kalibracja ---
    private boolean awaitingStop = false;
    private double stopCand = Double.NaN;
    private int stopFrames = 0;

    // --- statystyki do HUD ---
    private double lastStopErr = Double.NaN;
    private String status = "czeka";

    public String status() { return status; }
    public double vPass() { return vPass; }
    public boolean passKnown() { return passKnown; }
    public double lastStopErr() { return lastStopErr; }

    public void reset() {
        resetMotion();
        awaitingStop = false;
        firedThisRound = false;
        status = "czeka";
    }

    private void resetMotion() {
        seg.clear();
        dir = 0;
        lastX = Double.NaN;
        passKnown = false;
        passes = 0;
        vPass = 0;
    }

    private static double now() { return System.nanoTime() / 1_000_000.0; }

    // ---------------------------------------------------------------------------------
    // Klatka
    // ---------------------------------------------------------------------------------

    public void onFrame(double t, float white, float stopped, int panelWidth) {
        if (!Float.isNaN(white)) onWhite(t, white, panelWidth);
        else if (!Double.isNaN(lastX) && t - lastSeen > 300) {
            // wskaźnik zniknął / zmienił kolor – koniec ruchu w tej rundzie
            resetMotion();
            if (!awaitingStop) firedThisRound = false;
            status = "czeka na rundę";
        }

        if (awaitingStop) onStopCandidate(t, stopped);

        // strzał nie zadziałał? (wskaźnik dalej jedzie biały długo po strzale)
        if (firedThisRound && !scheduled && sentAt > 0 && t - sentAt > 700 && !Double.isNaN(lastX) && dir != 0) {
            firedThisRound = false;
            awaitingStop = false;
        }

        if (!firedThisRound && !scheduled && AutoKuzniaClient.canFire()) tryFire(t);
    }

    private void onWhite(double t, double x, int panelWidth) {
        lastSeen = t;
        if (Double.isNaN(lastX)) {
            lastX = x; lastChange = t; dir = 0; seg.clear();
            status = "wskaźnik stoi";
            return;
        }
        double dx = x - lastX;
        if (Math.abs(dx) < 0.75) {
            if (dir != 0 && t - lastChange > 250) { // przestał jechać
                seg.clear(); dir = 0; passKnown = false; passes = 0;
                status = "wskaźnik stoi";
            }
            return;
        }
        int d = dx > 0 ? 1 : -1;
        if (dir == 0) {
            dir = d; seg.clear();
            status = "pierwszy przelot – mierzę";
        } else if (d != dir) {
            finishSegment(panelWidth);
            dir = d; seg.clear();
        }
        seg.add(new double[]{t, x});
        lastX = x; lastChange = t;
    }

    private void finishSegment(int panelWidth) {
        int n = seg.size();
        if (n < 4) return;
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        for (double[] s : seg) { min = Math.min(min, s[1]); max = Math.max(max, s[1]); }
        if (max - min < panelWidth * 0.45) return; // to nie był pełny przelot
        // bez pierwszej i ostatniej próbki (okolice odbicia)
        int from = n >= 6 ? 1 : 0, to = n >= 6 ? n - 1 : n;
        double slope = Math.abs(regressionSlope(seg.subList(from, to)));
        if (slope < 0.005) return;
        vPass = passKnown ? (vPass + slope) / 2.0 : slope;
        passKnown = true;
        passes++;
        status = String.format(Locale.ROOT, "prędkość %.3f px/ms – celuję", vPass);
        AutoKuzniaClient.LOGGER.info("[AutoKuznia] Pełny przelot: {} próbek, prędkość {} px/ms", n,
                String.format(Locale.ROOT, "%.4f", slope));
    }

    private static double regressionSlope(List<double[]> pts) {
        double mt = 0, mx = 0;
        for (double[] p : pts) { mt += p[0]; mx += p[1]; }
        mt /= pts.size(); mx /= pts.size();
        double num = 0, den = 0;
        for (double[] p : pts) { num += (p[0] - mt) * (p[1] - mx); den += (p[0] - mt) * (p[0] - mt); }
        return den == 0 ? 0 : num / den;
    }

    // ---------------------------------------------------------------------------------
    // Model i strzał
    // ---------------------------------------------------------------------------------

    /** Pozycja teraz (px) z dopasowania fazy do próbek bieżącego przelotu przy znanej prędkości. */
    private double[] model(double t) {
        if (dir == 0) return null;
        double speed;
        if (passKnown) speed = vPass;
        else if (!KuzniaConfig.waitFullPass && seg.size() >= 4
                && seg.get(seg.size() - 1)[0] - seg.get(0)[0] >= 200) speed = Math.abs(regressionSlope(seg));
        else return null;
        int n = seg.size();
        if (n < 2) return null;
        double v = dir * speed;
        int from = n >= 3 ? 1 : 0; // pierwsza próbka po odbiciu bywa ucięta
        double sum = 0;
        for (int i = from; i < n; i++) sum += seg.get(i)[1] + v * (t - seg.get(i)[0]);
        double pos = sum / (n - from);
        // kontrola: czy próbki pasują do modelu (np. prędkość się nie zmieniła)
        double maxRes = Math.max(8.0, speed * 40.0);
        for (int i = from; i < n; i++) {
            double pred = pos - v * (t - seg.get(i)[0]);
            if (Math.abs(seg.get(i)[1] - pred) > maxRes) return null;
        }
        return new double[]{pos, v};
    }

    private void tryFire(double t) {
        double[] m = model(t);
        if (m == null) return;
        double pos = m[0], v = m[1];
        double toCenter = -pos / v;            // ms do przejścia przez środek
        if (toCenter < 0) return;              // już minął środek w tym przelocie
        double lead = AutoKuzniaClient.leadMs();
        double delay = toCenter - lead;        // kiedy wysłać spację
        if (delay < -3) return;                // za późno na ten przelot – poczekamy na następny
        if (delay > 45) return;                // jeszcze za wcześnie, następne klatki doprecyzują model

        scheduled = true;
        firedThisRound = true;
        fireV = v;
        long delayUs = (long) Math.max(0, delay * 1000.0);
        EXEC.schedule(this::sendJump, delayUs, TimeUnit.MICROSECONDS);
    }

    private void sendJump() {
        MinecraftClient mc = MinecraftClient.getInstance();
        boolean sent = false;
        try {
            ClientPlayerEntity p = mc.player;
            if (p != null && mc.getNetworkHandler() != null) {
                PlayerInput in = p.input.playerInput;
                PlayerInput jump = new PlayerInput(in.forward(), in.backward(), in.left(), in.right(),
                        true, in.sneak(), in.sprint());
                sentAt = now();
                mc.getNetworkHandler().sendPacket(new PlayerInputC2SPacket(jump));
                sent = true;
            }
        } catch (Throwable t) {
            AutoKuzniaClient.LOGGER.warn("[AutoKuznia] Nie udało się wysłać spacji", t);
        }
        final boolean ok = sent;
        mc.execute(() -> {
            scheduled = false;
            if (!ok) { firedThisRound = false; return; }
            AutoKuzniaClient.LOGGER.info("[AutoKuznia] SPACJA wysłana (v={} px/ms, wyprzedzenie {} ms)",
                    String.format(Locale.ROOT, "%.3f", fireV), String.format(Locale.ROOT, "%.0f", AutoKuzniaClient.leadMs()));
            // zwykłe wciśnięcie klawisza w następnym ticku: zwalnia stan skoku na serwerze
            // i działa jako zapas, gdyby serwer reagował tylko na prawdziwy skok
            AutoKuzniaClient.requestTickPress();
            awaitingStop = KuzniaConfig.autoCalibrate;
            stopCand = Double.NaN;
            stopFrames = 0;
            status = "strzał – sprawdzam wynik";
        });
    }

    // ---------------------------------------------------------------------------------
    // Kalibracja po zatrzymaniu
    // ---------------------------------------------------------------------------------

    private void onStopCandidate(double t, float stopped) {
        if (t - sentAt > 1500) { awaitingStop = false; return; }
        if (t - sentAt < 60 || Float.isNaN(stopped)) return;
        if (!Double.isNaN(stopCand) && Math.abs(stopped - stopCand) <= 1.5) stopFrames++;
        else { stopCand = stopped; stopFrames = 1; }
        if (stopFrames < 3) return;

        awaitingStop = false;
        lastStopErr = stopCand;
        double v = fireV;
        if (Math.abs(v) < 0.005) return;
        double corrMs = stopCand / v;          // >0 = kliknięto za późno → zwiększ wyprzedzenie
        if (Math.abs(corrMs) > 250) {
            AutoKuzniaClient.LOGGER.info("[AutoKuznia] Odchylenie {} px – zbyt duże, pomijam kalibrację",
                    String.format(Locale.ROOT, "%.1f", stopCand));
            return;
        }
        float before = KuzniaConfig.calibratedLeadMs;
        KuzniaConfig.calibratedLeadMs = (float) Math.max(-300, Math.min(400, before + 0.5 * corrMs));
        KuzniaConfig.save();
        status = String.format(Locale.ROOT, "stanął %.0f px od środka", stopCand);
        AutoKuzniaClient.LOGGER.info("[AutoKuznia] Zatrzymanie {} px od środka → wyprzedzenie {} → {} ms",
                String.format(Locale.ROOT, "%.1f", stopCand),
                String.format(Locale.ROOT, "%.0f", before),
                String.format(Locale.ROOT, "%.0f", KuzniaConfig.calibratedLeadMs));
        AutoKuzniaClient.onRoundResult(stopCand, PixelTracker.guiScale());
    }
}
