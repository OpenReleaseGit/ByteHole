package app.bytehole.ai;

import java.util.Random;

/**
 * Makes speech sound like mission control on the radio: one of these is one transmission. It opens with the key being
 * pressed, a burst of static and the high beep of the Apollo recordings, and closes with the slightly lower one. In
 * between, the voice goes through what a real link did to it: a headset microphone, a narrow band, a compressor that
 * evens out every word and drives the transmitter hard, and a signal that fades a little and crackles now and then.
 */
final class Radio {
    // NASA's Quindar tones, which switched the transmitter at the ground station on and off.
    private static final double KEY_DOWN = 2525, KEY_UP = 2475, TONE_SECONDS = 0.25;
    private static final double LOWEST = 300, HIGHEST = 3000;
    private static final float LOUDNESS = 0.80f, HISS = 0.022f, HISS_IN_PAUSES = 0.040f;

    private final int rate;
    private final Random chance;
    private final Filter[] microphone, air;
    private final float[] helmet;
    private int at;
    private float level = 0.05f, fade = 1, fadeTo = 1, crackle;

    Radio(int rate, long seed) {
        this.rate = rate;
        this.chance = new Random(seed);
        this.helmet = new float[rate / 200];
        microphone = new Filter[] {highPass(LOWEST, 0.54), highPass(LOWEST, 1.31), lowPass(HIGHEST, 0.54), lowPass(HIGHEST, 1.31), peak(1900, 0.9, 7)};
        air = new Filter[] {highPass(LOWEST, 0.54), highPass(LOWEST, 1.31), lowPass(HIGHEST, 0.51), lowPass(HIGHEST, 0.60), lowPass(HIGHEST, 0.90), lowPass(HIGHEST, 2.56)};
    }

    /** The sound before the first word: the key, the squelch opening, and the beep. */
    float[] open() {
        float[] out = new float[samples(0.62)];
        key(out, 0);
        burst(out, samples(0.012), samples(0.13), 0.50f);
        tone(out, samples(0.19), KEY_DOWN);
        return sent(out);
    }

    /** The words, or the silence between them, in which the open channel keeps hissing. */
    float[] speak(float[] voice) {
        float[] out = new float[voice.length];
        for (int i = 0; i < voice.length; i++) {
            // Two short echoes, as from the inside of a helmet.
            float heard = voice[i] + 0.28f * before(0.0011) + 0.16f * before(0.0027);
            helmet[at] = voice[i];
            at = (at + 1) % helmet.length;
            for (Filter f : microphone) heard = f.pass(heard);
            float loud = Math.abs(heard);
            level += (loud - level) * (loud > level ? step(0.004) : step(0.16));
            float gain = (float) Math.pow(0.30 / Math.max(level, 0.012), 0.8);
            out[i] = 1.05f * driven(heard * gain);
        }
        return sent(out);
    }

    /** The sound after the last word: the beep, and the squelch closing. */
    float[] close() {
        float[] out = new float[samples(0.68)];
        tone(out, samples(0.14), KEY_UP);
        burst(out, samples(0.44), samples(0.17), 0.50f);
        key(out, samples(0.61));
        float[] sent = sent(out);
        // The receiver goes quiet all at once.
        int end = samples(0.625);
        for (int i = end; i < sent.length; i++) sent[i] *= Math.max(0, 1 - (i - end) / (0.004f * rate));
        return sent;
    }

    /** What the receiver makes of it: static, crackle and fading, all in the narrow band. */
    private float[] sent(float[] signal) {
        for (int i = 0; i < signal.length; i++) {
            if (chance.nextInt(rate * 2 / 3) == 0) crackle = (chance.nextBoolean() ? 1 : -1) * (0.08f + 0.22f * chance.nextFloat());
            if (chance.nextInt(rate / 3) == 0) fadeTo = 0.80f + 0.20f * chance.nextFloat();
            fade += (fadeTo - fade) * step(0.12);
            // The receiver turns itself up when nobody speaks, so the hiss swells between words.
            float hiss = HISS + (HISS_IN_PAUSES - HISS) * Math.clamp(1 - level * 12, 0, 1);
            float x = signal[i] * fade + (float) chance.nextGaussian() * hiss * (2 - fade) * 1.6f + crackle;
            crackle *= 1 - step(0.0006);
            for (Filter f : air) x = f.pass(x);
            signal[i] = (float) Math.tanh(x * 1.15) * LOUDNESS;
        }
        return signal;
    }

    private void tone(float[] out, int from, double hertz) {
        int length = samples(TONE_SECONDS), edge = samples(0.004);
        for (int i = 0; i < length; i++) out[from + i] += 0.17f * Math.min(1, Math.min(i, length - i) / (float) edge) * (float) Math.sin(2 * Math.PI * hertz * i / rate);
    }

    private void burst(float[] out, int from, int length, float loud) {
        for (int i = 0; i < length; i++) {
            float shape = Math.min(1, i / (0.004f * rate)) * (float) Math.pow(1 - i / (float) length, 0.7);
            out[from + i] += loud * shape * (float) chance.nextGaussian();
        }
    }

    /** The click of the push-to-talk key. */
    private void key(float[] out, int from) {
        for (int i = 0; i < samples(0.012); i++) out[from + i] += 0.9f * (float) (Math.exp(-i / (0.0022 * rate)) * Math.sin(2 * Math.PI * 720 * i / rate));
    }

    /** An overdriven transmitter: it clips softly, and a little more on one side than on the other. */
    private static float driven(float x) { return (float) (Math.tanh(2.1 * x + 0.12) - 0.1194); }

    private float before(double seconds) { return helmet[Math.floorMod(at - samples(seconds), helmet.length)]; }

    private int samples(double seconds) { return (int) (seconds * rate); }

    /** How far a value moves towards another in one sample, to get most of the way in the given time. */
    private float step(double seconds) { return (float) (1 - Math.exp(-1 / (seconds * rate))); }

    // ---- Filters, after Robert Bristow-Johnson's cookbook ----

    private Filter highPass(double hertz, double q) {
        double w = 2 * Math.PI * hertz / rate, c = Math.cos(w), a = Math.sin(w) / (2 * q);
        return new Filter((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a);
    }

    private Filter lowPass(double hertz, double q) {
        double w = 2 * Math.PI * hertz / rate, c = Math.cos(w), a = Math.sin(w) / (2 * q);
        return new Filter((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a);
    }

    private Filter peak(double hertz, double q, double decibels) {
        double w = 2 * Math.PI * hertz / rate, c = Math.cos(w), a = Math.sin(w) / (2 * q), g = Math.pow(10, decibels / 40);
        return new Filter(1 + a * g, -2 * c, 1 - a * g, 1 + a / g, -2 * c, 1 - a / g);
    }

    private static final class Filter {
        private final double b0, b1, b2, a1, a2;
        private double s1, s2;

        Filter(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = b0 / a0;
            this.b1 = b1 / a0;
            this.b2 = b2 / a0;
            this.a1 = a1 / a0;
            this.a2 = a2 / a0;
        }

        float pass(float x) {
            double y = b0 * x + s1;
            s1 = b1 * x - a1 * y + s2;
            s2 = b2 * x - a2 * y;
            return (float) y;
        }
    }
}
