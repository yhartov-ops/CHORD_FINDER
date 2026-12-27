package com.chordfinder.app;

import java.util.ArrayList;
import java.util.List;

/**
 * Chord detector from the TuneBox app (second analysis engine, chosen in Settings).
 *
 *
 * Finds the chords of a recording. Feed it the sound, then call find().
 * Steps: spectrum on a semitone scale, tuning, removal of overtones, note content per pitch class,
 * and the most likely chord sequence (Viterbi).
 */
final class TuneBoxChords {
    static final int RATE = 11025, HOP = 1024, TYPES = 7;
    /** Type numbers: major, minor, 7, m7, maj7, sus4, dim. */
    private static final int[][] TONES = {{0, 4, 7}, {0, 3, 7}, {0, 4, 7, 10}, {0, 3, 7, 10}, {0, 4, 7, 11}, {0, 5, 7}, {0, 3, 6}};
    /** Rarer chords have to be clearer than plain ones to be chosen. */
    static final double[] COST = {0, 0, 0.07, 0.063, 0.07, 0.105, 0.11};
    static final double SWITCH = 5, SHARP = 9, BASS = 0.28, NONE = 0.52;

    private static final int LOW = 28, NOTES = 64, PER = 3, BINS = (NOTES + 24) * PER; // E1 up
    private static final int BIG = 8192, SMALL = 4096;

    private float[] pcm = new float[RATE * 60];
    private int len;
    private final double step;
    private double at;
    private final float[][] kernel;
    private final int half;
    private float[] hist;
    private int histLen;

    TuneBoxChords(int rate) {
        step = (double) rate / RATE;
        half = (int) Math.ceil(9 * Math.max(1, step));
        double cut = Math.min(1, 0.88 / step);
        kernel = new float[33][2 * half];
        for (int p = 0; p <= 32; p++) for (int i = 0; i < 2 * half; i++) {
            double t = i - half + 1 - p / 32.0, w = 0.5 + 0.5 * Math.cos(Math.PI * t / (half + 1));
            kernel[p][i] = (float) (cut * (Math.abs(t) < 1e-9 ? 1 : Math.sin(Math.PI * cut * t) / (Math.PI * cut * t)) * w);
        }
        hist = new float[2 * half + 16384];
        histLen = half - 1; // silence before the start
        at = half - 1;
    }

    /** Adds stereo sound, brought down to one channel and 11 kHz. */
    void add(float[] x, int frames) {
        for (int f = 0; f < frames; f++) {
            if (histLen == hist.length) flush();
            hist[histLen++] = (x[f * 2] + x[f * 2 + 1]) * 0.5f;
        }
        flush();
    }

    private void flush() {
        while ((int) at + half < histLen) {
            int i = (int) at;
            float[] k = kernel[(int) ((at - i) * 32 + 0.5)];
            float s = 0;
            for (int j = 0, q = i - half + 1; j < k.length; j++, q++) s += hist[q] * k[j];
            if (len == pcm.length) pcm = java.util.Arrays.copyOf(pcm, len * 2);
            pcm[len++] = s;
            at += step;
        }
        int drop = (int) at - half + 1;
        if (drop > 0) {
            System.arraycopy(hist, drop, hist, 0, histLen - drop);
            histLen -= drop;
            at -= drop;
        }
    }

    static final class Result {
        final List<int[]> chords = new ArrayList<>(); // {start ms, root 0-11 or -1, type}
        int key;      // 0-11
        boolean minor;
        double cents; // how far the recording is from A=440
    }

    Result find() {
        int frames = Math.max(1, len / HOP);
        float[][] log = spectrum(frames);
        double shift = tuning(log);
        float[][] treble = new float[frames][12], bass = new float[frames][12];
        notes(log, shift, treble, bass);
        log = null;
        float[] loud = new float[frames];
        float top = 0;
        for (int f = 0; f < frames; f++) {
            for (int i = f * HOP; i < Math.min(len, (f + 1) * HOP); i++) loud[f] += pcm[i] * pcm[i];
            top = Math.max(top, loud[f]);
        }
        smooth(treble, 4);
        smooth(bass, 3);
        int[] path = viterbi(treble, bass, loud, top * 1e-4f);
        Result r = new Result();
        r.cents = shift * 100;
        int n = 0;
        while (n < frames) {
            int e = n;
            while (e < frames && path[e] == path[n]) e++;
            int c = path[n];
            r.chords.add(new int[]{(int) (n * 1000L * HOP / RATE), c < 0 ? -1 : c / TYPES, c < 0 ? 0 : c % TYPES});
            n = e;
        }
        key(r.chords, len * 1000L / RATE, r);
        return r;
    }

    // ---- steps ----

    private float[][] spectrum(int frames) {
        float[][] out = new float[frames][BINS];
        double[][][] w = {weights(BIG), weights(SMALL)};
        int[][] from = {starts(BIG), starts(SMALL)};
        float[] wb = hann(BIG), ws = hann(SMALL);
        Fft fb = new Fft(BIG), fs = new Fft(SMALL);
        float[] re = new float[BIG], im = new float[BIG], mag = new float[BIG / 2 + 1];
        int split = (57 - LOW) * PER; // long window below A3, short above
        for (int f = 0; f < frames; f++) {
            int mid = f * HOP + HOP / 2;
            for (int part = 0; part < 2; part++) {
                int size = part == 0 ? BIG : SMALL;
                float[] win = part == 0 ? wb : ws;
                for (int i = 0, p = mid - size / 2; i < size; i++, p++) {
                    re[i] = p >= 0 && p < len ? pcm[p] * win[i] : 0;
                    im[i] = 0;
                }
                (part == 0 ? fb : fs).run(re, im);
                for (int i = 0; i <= size / 2; i++) mag[i] = (float) Math.sqrt(re[i] * re[i] + im[i] * im[i]) / size;
                for (int b = part == 0 ? 0 : split; b < (part == 0 ? split : BINS); b++) {
                    double s = 0;
                    double[] k = w[part][b];
                    for (int j = 0, q = from[part][b]; j < k.length && q < size / 2; j++, q++) s += k[j] * mag[q];
                    out[f][b] = (float) s;
                }
            }
        }
        return out;
    }

    private static double hz(double bin) { return 440 * Math.pow(2, (LOW + (bin - 1) / PER - 69) / 12); }

    private static double width(int b, int size) { return Math.max(hz(b + 1) - hz(b), 1.0 * RATE / size) * size / RATE; }

    private static int[] starts(int size) {
        int[] s = new int[BINS];
        for (int b = 0; b < BINS; b++) s[b] = (int) Math.max(0, Math.ceil(hz(b) * size / RATE - width(b, size)));
        return s;
    }

    private static double[][] weights(int size) {
        double[][] w = new double[BINS][];
        int[] s = starts(size);
        for (int b = 0; b < BINS; b++) {
            double c = hz(b) * size / RATE, d = width(b, size);
            int n = Math.max(1, (int) Math.floor(c + d) - s[b] + 1);
            w[b] = new double[n];
            double t = 0;
            for (int i = 0; i < n; i++) t += w[b][i] = Math.max(0, 0.5 + 0.5 * Math.cos(Math.PI * Math.min(1, Math.abs(s[b] + i - c) / d)));
            if (t > 0) for (int i = 0; i < n; i++) w[b][i] /= t;
        }
        return w;
    }

    private static float[] hann(int n) {
        float[] w = new float[n];
        for (int i = 0; i < n; i++) w[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / n));
        return w;
    }

    /** In semitones, -0.5..0.5. */
    private static double tuning(float[][] log) {
        double x = 0, y = 0;
        for (float[] l : log) for (int b = (48 - LOW) * PER; b < (90 - LOW) * PER; b++) {
            double a = 2 * Math.PI * (b % PER - 1) / PER;
            x += l[b] * Math.cos(a);
            y += l[b] * Math.sin(a);
        }
        return Math.atan2(y, x) / (2 * Math.PI);
    }

    private static void notes(float[][] log, double shift, float[][] treble, float[][] bass) {
        // Overtone pattern of one note, the same for all notes on this scale
        int parts = 10;
        int[] off = new int[parts];
        float[] amp = new float[parts];
        for (int k = 0; k < parts; k++) {
            off[k] = (int) Math.round(12 * PER * Math.log(k + 1) / Math.log(2));
            amp[k] = (float) Math.pow(0.72, k);
        }
        float[] near = {0.55f, 1, 0.55f};
        float[] v = new float[BINS], fit = new float[BINS], a = new float[NOTES];
        float[] wt = new float[NOTES], wb = new float[NOTES];
        for (int n = 0; n < NOTES; n++) {
            double m = LOW + n;
            wt[n] = (float) Math.exp(-Math.pow((m - 62) / 15, 2)) * (m < 45 ? 0.3f : 1);
            wb[n] = m > 55 ? 0 : (float) Math.exp(-Math.pow((m - 40) / 10, 2));
        }
        double[] sum = new double[BINS + 1], sq = new double[BINS + 1];
        for (int f = 0; f < log.length; f++) {
            float[] l = log[f];
            for (int b = 0; b < BINS; b++) { // retune
                double p = b + shift * PER;
                int i = (int) Math.floor(p);
                double t = p - i;
                float lo = i < 0 || i >= BINS ? 0 : l[i], hi = i + 1 < 0 || i + 1 >= BINS ? 0 : l[i + 1];
                v[b] = (float) (lo * (1 - t) + hi * t);
            }
            for (int b = 0; b < BINS; b++) { sum[b + 1] = sum[b] + v[b]; sq[b + 1] = sq[b] + v[b] * v[b]; }
            float tot = 0;
            for (int b = 0; b < BINS; b++) { // keep what stands out from its surroundings, evened out over the range
                int lo = Math.max(0, b - 18), hi = Math.min(BINS, b + 19), n = hi - lo;
                double mean = (sum[hi] - sum[lo]) / n, sd = Math.sqrt(Math.max(0, (sq[hi] - sq[lo]) / n - mean * mean));
                fit[b] = v[b] > mean && sd > 1e-9 ? (float) ((v[b] - mean) / sd) : 0;
            }
            System.arraycopy(fit, 0, v, 0, BINS);
            for (float q : v) tot += q;
            if (tot <= 0) continue;
            java.util.Arrays.fill(a, 1);
            for (int it = 0; it < 18; it++) { // non-negative fit of the notes to the spectrum
                java.util.Arrays.fill(fit, 1e-6f);
                for (int n = 0; n < NOTES; n++) if (a[n] > 1e-5f) for (int k = 0; k < parts; k++) for (int d = 0; d < 3; d++) {
                    int b = n * PER + off[k] + d;
                    if (b < BINS) fit[b] += a[n] * amp[k] * near[d];
                }
                for (int n = 0; n < NOTES; n++) if (a[n] > 1e-5f) {
                    float up = 0, dn = 1e-6f;
                    for (int k = 0; k < parts; k++) for (int d = 0; d < 3; d++) {
                        int b = n * PER + off[k] + d;
                        if (b < BINS) { float g = amp[k] * near[d]; up += g * v[b]; dn += g * fit[b]; }
                    }
                    a[n] *= up / dn;
                }
            }
            for (int n = 0; n < NOTES; n++) {
                treble[f][(LOW + n) % 12] += a[n] * wt[n];
                bass[f][(LOW + n) % 12] += a[n] * wb[n];
            }
        }
    }

    private static void smooth(float[][] x, int r) {
        float[][] o = new float[x.length][12];
        float[] w = new float[2 * r + 1];
        for (int c = 0; c < 12; c++) for (int f = 0; f < x.length; f++) {
            int n = 0;
            for (int i = Math.max(0, f - r); i <= Math.min(x.length - 1, f + r); i++) w[n++] = x[i][c];
            java.util.Arrays.sort(w, 0, n);
            o[f][c] = w[n / 2];
        }
        for (int f = 0; f < x.length; f++) x[f] = o[f];
    }

    private static int[] viterbi(float[][] tr, float[][] ba, float[] loud, float quiet) {
        int s = 12 * TYPES + 1, n = tr.length; // the last state = no chord
        double[][] tpl = new double[12 * TYPES][12];
        for (int c = 0; c < tpl.length; c++) for (int t : TONES[c % TYPES]) tpl[c][(c / TYPES + t) % 12] = 1 / Math.sqrt(TONES[c % TYPES].length);
        double[] now = new double[s], old = new double[s];
        short[][] back = new short[n][s];
        for (int f = 0; f < n; f++) {
            double nt = 1e-9, mb = 1e-9;
            for (int i = 0; i < 12; i++) { nt += tr[f][i] * tr[f][i]; mb = Math.max(mb, ba[f][i]); }
            nt = Math.sqrt(nt);
            int best = 0;
            for (int i = 1; i < s; i++) if (old[i] > old[best]) best = i;
            for (int c = 0; c < s; c++) {
                double e;
                if (c == s - 1) e = loud[f] <= quiet || nt < 1e-6 ? 2 : NONE;
                else {
                    e = 0;
                    for (int i = 0; i < 12; i++) e += tpl[c][i] * tr[f][i];
                    e = e / nt - COST[c % TYPES] + BASS * ba[f][c / TYPES] / mb;
                }
                double stay = old[c], move = old[best] - SWITCH;
                back[f][c] = (short) (stay >= move ? c : best);
                now[c] = Math.max(stay, move) + e * SHARP * HOP / RATE * 4;
            }
            double[] t = old; old = now; now = t;
        }
        int[] p = new int[n];
        int c = 0;
        for (int i = 1; i < s; i++) if (old[i] > old[c]) c = i;
        for (int f = n - 1; f >= 0; f--) { p[f] = c == s - 1 ? -1 : c; c = back[f][c]; }
        return p;
    }

    // How at home a major or minor chord is on each degree of a key
    private static final double[][] HOME = {
            {1, -.4, 0, .1, .1, .8, -.4, .85, .1, .1, .4, -.3}, {-.2, -.4, .65, -.4, .5, .1, -.2, .1, -.4, .75, -.4, -.1}, // major key: major, minor chords
            {.1, .1, -.1, .7, -.4, .1, -.4, .7, .75, -.4, .75, -.4}, {1, -.4, .1, -.2, -.4, .8, -.4, .55, -.3, -.2, .1, -.4}}; // minor key

    private static void key(List<int[]> ch, long endMs, Result r) {
        double best = -1e9;
        for (int k = 0; k < 24; k++) {
            double v = 0;
            for (int i = 0; i < ch.size(); i++) {
                int[] c = ch.get(i);
                if (c[1] < 0) continue;
                long d = (i + 1 < ch.size() ? ch.get(i + 1)[0] : endMs) - c[0];
                boolean m = c[2] == 1 || c[2] == 3 || c[2] == 6;
                v += d * HOME[(k < 12 ? 0 : 2) + (m ? 1 : 0)][(c[1] - k % 12 + 12) % 12];
            }
            for (int e = 0; e < 2; e++) { // songs tend to begin and end at home
                int i = e == 0 ? 0 : ch.size() - 1;
                while (i >= 0 && i < ch.size() && ch.get(i)[1] < 0) i += e == 0 ? 1 : -1;
                if (i < 0 || i >= ch.size()) continue;
                int[] c = ch.get(i);
                if (c[1] == k % 12 && (c[2] == 1 || c[2] == 3) == k >= 12) v += endMs * 0.05;
            }
            if (v > best) { best = v; r.key = k % 12; r.minor = k >= 12; }
        }
    }

    private static final class Fft {
        final int n;
        final float[] cos, sin;
        final int[] rev;

        Fft(int n) {
            this.n = n;
            cos = new float[n / 2];
            sin = new float[n / 2];
            rev = new int[n];
            for (int i = 0; i < n / 2; i++) { cos[i] = (float) Math.cos(2 * Math.PI * i / n); sin[i] = (float) -Math.sin(2 * Math.PI * i / n); }
            for (int i = 1, b = Integer.numberOfTrailingZeros(n); i < n; i++) rev[i] = Integer.reverse(i) >>> (32 - b);
        }

        void run(float[] re, float[] im) {
            for (int i = 0; i < n; i++) {
                int j = rev[i];
                if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
            }
            for (int s = 2; s <= n; s <<= 1) for (int i = 0, h = s / 2, k = n / s; i < n; i += s) for (int j = 0; j < h; j++) {
                float c = cos[j * k], d = sin[j * k], x = re[i + j + h], y = im[i + j + h];
                float p = x * c - y * d, q = x * d + y * c;
                re[i + j + h] = re[i + j] - p;
                im[i + j + h] = im[i + j] - q;
                re[i + j] += p;
                im[i + j] += q;
            }
        }
    }
}
