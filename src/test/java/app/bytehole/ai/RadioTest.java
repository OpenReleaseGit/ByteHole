package app.bytehole.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class RadioTest {
    private static final int RATE = 44100;

    /** How strong one pitch is, between 0 and 1. */
    private static double strength(float[] sound, int from, int to, double hertz) {
        double re = 0, im = 0;
        for (int i = from; i < to; i++) {
            re += sound[i] * Math.cos(2 * Math.PI * hertz * i / RATE);
            im += sound[i] * Math.sin(2 * Math.PI * hertz * i / RATE);
        }
        return 2 * Math.hypot(re, im) / (to - from);
    }

    private static double loudness(float[] sound, int from, int to) {
        double sum = 0;
        for (int i = from; i < to; i++) sum += sound[i] * sound[i];
        return Math.sqrt(sum / (to - from));
    }

    private static float[] pitches(int samples, float loud, double... hertz) {
        float[] out = new float[samples];
        for (int i = 0; i < samples; i++) for (double h : hertz) out[i] += loud * (float) Math.sin(2 * Math.PI * h * i / RATE);
        return out;
    }

    @Test
    void everyTransmissionOpensAndClosesWithItsBeep() {
        Radio radio = new Radio(RATE, 1);
        float[] open = radio.open(), close = radio.close();
        int from = RATE * 21 / 100, to = RATE * 42 / 100;
        assertTrue(strength(open, from, to, 2525) > 0.05);
        assertTrue(strength(open, from, to, 2525) > 5 * strength(open, from, to, 2475));
        from = RATE * 16 / 100;
        to = RATE * 37 / 100;
        assertTrue(strength(close, from, to, 2475) > 5 * strength(close, from, to, 2525));
        assertTrue(loudness(open, RATE / 50, RATE / 10) > 0.05, "static when the key goes down");
        assertEquals(0, loudness(close, close.length - RATE / 50, close.length), 1e-6, "and silence once the channel is closed");
    }

    @Test
    void theVoiceFitsANarrowBand() {
        float[] out = new Radio(RATE, 1).speak(pitches(RATE, 0.1f, 80, 1000, 6000));
        double kept = strength(out, RATE / 4, RATE, 1000);
        assertTrue(kept > 0.1);
        assertTrue(strength(out, RATE / 4, RATE, 80) < kept / 50);
        assertTrue(strength(out, RATE / 4, RATE, 6000) < kept / 50);
    }

    @Test
    void quietAndLoudWordsComeOutAlikeAndAboveTheStatic() {
        float[] quiet = new Radio(RATE, 1).speak(pitches(RATE, 0.05f, 1000)), loud = new Radio(RATE, 1).speak(pitches(RATE, 0.5f, 1000)), none = new Radio(RATE, 1).speak(new float[RATE]);
        double a = loudness(quiet, RATE / 4, RATE), b = loudness(loud, RATE / 4, RATE), hiss = loudness(none, RATE / 4, RATE);
        assertTrue(b < 2 * a, "ten times louder in, less than twice as loud out");
        assertTrue(hiss > 0.003 && hiss < a / 4, "the channel hisses, softly");
        for (float[] sound : Arrays.asList(quiet, loud, none)) for (float x : sound) assertTrue(Math.abs(x) <= 1);
    }
}
