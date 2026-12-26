package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.util.Map;

/** Asks a server on the internet to knock on our port, which is the only sure way to know that peers can. */
public final class PortCheck {
    public enum State { IDLE, RUNNING, OPEN, CLOSED, FAILED }

    private static final String SOURCE = "https://ifconfig.co/port/";

    private volatile State state = State.IDLE;

    public State state() { return state; }

    public synchronized void start(int port) {
        if (state == State.RUNNING) return;
        state = State.RUNNING;
        Thread.ofVirtual().name("port-check").start(() -> {
            try {
                state = read(Web.get(SOURCE + port, "Accept", "application/json").text());
            } catch (IOException | RuntimeException e) {
                Log.info("Port check failed: " + e);
                state = State.FAILED;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    static State read(String json) {
        return Json.parse(json) instanceof Map<?, ?> m && m.get("reachable") instanceof Boolean open ? open ? State.OPEN : State.CLOSED : State.FAILED;
    }
}
