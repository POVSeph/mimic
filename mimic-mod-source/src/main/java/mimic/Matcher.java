package mimic;

/** Compares loudness shape and tone over time, ignoring overall volume and (mostly) length. */
final class Matcher {
    static final int STEPS = 24, BANDS = 16, N = 1024;

    static int score(short[] a, int ra, short[] b, int rb) {
        if (peak(b) < 1500) return 0; // silence
        double[][] x = features(a, ra), y = features(b, rb);
        double loud = 0, tone = 0, weight = 0;
        for (int i = 0; i < STEPS; i++) {
            loud += 1 - Math.abs(x[i][BANDS] - y[i][BANDS]);
            double dot = 0, nx = 0, ny = 0;
            for (int k = 0; k < BANDS; k++) {
                dot += x[i][k] * y[i][k];
                nx += x[i][k] * x[i][k];
                ny += y[i][k] * y[i][k];
            }
            double w = x[i][BANDS];
            tone += w * Math.max(0, dot / (Math.sqrt(nx * ny) + 1e-9));
            weight += w;
        }
        double s = 0.4 * loud / STEPS + 0.6 * tone / (weight + 1e-9);
        return (int) Math.round(100 * Math.max(0, Math.min(1, s)));
    }

    static int peak(short[] d) {
        int p = 0;
        for (short v : d) p = Math.max(p, Math.abs(v));
        return p;
    }

    static double[][] features(short[] d, int rate) {
        int start = 0, end = d.length - 1, gate = peak(d) / 10;
        while (start < end && Math.abs(d[start]) <= gate) start++;
        while (end > start && Math.abs(d[end]) <= gate) end--;
        double[][] out = new double[STEPS][BANDS + 1];
        double max = 1e-9;
        for (int i = 0; i < STEPS; i++) {
            int from = start + (int) ((long) (end - start) * i / STEPS);
            double energy = 0, mean = 0;
            for (int j = 0; j < N && from + j < d.length; j++) energy += (double) d[from + j] * d[from + j];
            out[i][BANDS] = Math.sqrt(energy / N);
            max = Math.max(max, out[i][BANDS]);
            for (int k = 0; k < BANDS; k++) { // Goertzel on log-spaced frequencies
                double f = 100 * Math.pow(60, k / (double) (BANDS - 1));
                double c = 2 * Math.cos(2 * Math.PI * f / rate), s1 = 0, s2 = 0;
                for (int j = 0; j < N && from + j < d.length; j++) {
                    double s = d[from + j] * (0.5 - 0.5 * Math.cos(2 * Math.PI * j / N)) + c * s1 - s2;
                    s2 = s1;
                    s1 = s;
                }
                out[i][k] = Math.log(s1 * s1 + s2 * s2 - c * s1 * s2 + 1);
                mean += out[i][k] / BANDS;
            }
            for (int k = 0; k < BANDS; k++) out[i][k] -= mean;
        }
        for (double[] step : out) step[BANDS] /= max;
        return out;
    }
}
