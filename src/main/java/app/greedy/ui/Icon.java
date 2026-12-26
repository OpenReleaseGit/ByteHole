package app.greedy.ui;

import java.nio.ByteBuffer;

/** The app icon, computed rather than stored: a dark sphere, its photon ring and a tilted disc. */
public final class Icon {
    private Icon() {}

    /** Writes size x size RGBA pixels. */
    public static void paint(int size, ByteBuffer rgba) {
        int samples = 4;
        for (int py = 0; py < size; py++) {
            for (int px = 0; px < size; px++) {
                double r = 0, g = 0, b = 0, a = 0;
                for (int s = 0; s < samples * samples; s++) {
                    double x = ((px + (s % samples + 0.5) / samples) / size * 2 - 1) * 1.04;
                    double y = ((py + (s / samples + 0.5) / samples) / size * 2 - 1) * 1.04;
                    double[] c = sample(x, y);
                    r += c[0] * c[3];
                    g += c[1] * c[3];
                    b += c[2] * c[3];
                    a += c[3];
                }
                double n = samples * samples, w = Math.max(a, 1e-6);
                rgba.put(channel(r / w)).put(channel(g / w)).put(channel(b / w)).put(channel(a / n));
            }
        }
        rgba.flip();
    }

    private static double[] sample(double x, double y) {
        double tilt = -0.32, u = x * Math.cos(tilt) + y * Math.sin(tilt), v = y * Math.cos(tilt) - x * Math.sin(tilt);
        double sphere = Math.hypot(x, y);
        double disc = Math.hypot(u, v / 0.24);
        boolean inDisc = disc > 0.60 && disc < 1.0;
        boolean front = v > 0;
        if (inDisc && (front || sphere > 0.52)) {
            double t = (disc - 0.60) / 0.40;
            double side = 0.75 + 0.25 * -u;
            return new double[] {1.0 * side, (0.86 - 0.52 * t) * side, (0.66 - 0.56 * t) * side, t > 0.85 ? (1 - t) / 0.15 : 1};
        }
        if (sphere < 0.50) return new double[] {0.02, 0.015, 0.03, 1};
        if (sphere < 0.60) return new double[] {1.0, 0.72, 0.42, 1};
        return new double[] {0, 0, 0, 0};
    }

    private static byte channel(double value) {
        return (byte) Math.round(Math.clamp(value, 0, 1) * 255);
    }
}
