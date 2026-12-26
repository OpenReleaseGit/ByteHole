package app.bytehole.net;

import app.bytehole.core.Log;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * Checks the air between this PC and the router, and nothing beyond it: pings the router for a few seconds and looks
 * at how quickly and how reliably it answers.
 */
public final class WifiTest {
    public enum State { IDLE, RUNNING, GOOD, FAIR, POOR, FAILED }

    public record Result(State state, String text) {}

    private static final int PINGS = 50, GAP_MILLIS = 60, TIMEOUT_MILLIS = 1000, GIVE_UP_AFTER = 4;
    private static final long LONGEST_NANOS = 12_000_000_000L;

    private volatile Result result = new Result(State.IDLE, "");

    public Result result() { return result; }

    /** Takes about four seconds. */
    public void run(Link link) throws InterruptedException {
        result = new Result(State.RUNNING, "");
        List<Double> replies = new ArrayList<>();
        int sent = 0;
        try {
            if (!link.gateway().isEmpty()) {
                InetAddress router = InetAddress.getByName(link.gateway());
                long deadline = System.nanoTime() + LONGEST_NANOS;
                while (sent < PINGS && System.nanoTime() < deadline && !(sent == GIVE_UP_AFTER && replies.isEmpty())) {
                    long start = System.nanoTime();
                    sent++;
                    if (router.isReachable(TIMEOUT_MILLIS)) replies.add((System.nanoTime() - start) / 1e6);
                    Thread.sleep(GAP_MILLIS);
                }
            }
        } catch (IOException e) {
            Log.info("Wi-Fi test failed: " + e);
        } finally {
            result = judge(replies, sent, link.signalPercent());
        }
    }

    /** @param replies milliseconds each answered ping took */
    static Result judge(List<Double> replies, int sent, int signalPercent) {
        if (replies.isEmpty()) return new Result(State.FAILED, "Your router doesn't answer this test. Some routers and VPNs block it.");
        List<Double> sorted = replies.stream().sorted().toList();
        long typical = Math.max(1, Math.round(sorted.get(sorted.size() / 2)));
        long slow = Math.max(1, Math.round(sorted.get((int) (sorted.size() * 0.9))));
        long lost = Math.round((sent - replies.size()) * 100.0 / sent);
        String detail = "Router answers in " + typical + " ms" + (slow > typical * 3 && slow > 15 ? ", at times " + slow + " ms" : "")
                + (lost > 0 ? ", " + lost + "% lost." : ", nothing lost.");
        boolean weak = signalPercent > 0 && signalPercent < 50;
        if (lost >= 5 || slow >= 100 || weak) return new Result(State.POOR, "Unsteady. " + detail + " Move closer to the router, or use a cable.");
        if (lost > 0 || slow >= 30) return new Result(State.FAIR, "Fair. " + detail);
        return new Result(State.GOOD, "Steady. " + detail);
    }
}
