package app.bytehole.win;

import app.bytehole.core.Log;
import java.io.IOException;
import java.util.function.Consumer;

/** Puts the PC to sleep or shuts it down after a countdown the user can stop. */
public final class Shutdown {
    public static final int WARNING_SECONDS = 60;

    private final Consumer<String> run;
    private String action = "";
    private long deadline;

    public Shutdown() { this(Shutdown::execute); }

    Shutdown(Consumer<String> run) { this.run = run; }

    /** {@code action} is "sleep" or "shutdown". */
    public synchronized void begin(String action, long nowMillis) {
        this.action = action;
        deadline = nowMillis + WARNING_SECONDS * 1000L;
    }

    public synchronized void cancel() { action = ""; }

    /** What is about to happen, or an empty string. */
    public synchronized String action() { return action; }

    public synchronized long secondsLeft(long nowMillis) { return Math.max(0, (deadline - nowMillis + 999) / 1000); }

    /** Call about once a second. */
    public synchronized void tick(long nowMillis) {
        if (action.isEmpty() || nowMillis < deadline) return;
        String now = action;
        action = "";
        run.accept(now);
    }

    private static void execute(String action) {
        if (!Windows.PRESENT) return;
        try {
            Log.info("Downloads are done: " + action);
            if (action.equals("shutdown")) new ProcessBuilder("shutdown.exe", "/s", "/t", "0").start();
            else new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                    "Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.Application]::SetSuspendState('Suspend', $false, $false)").start();
        } catch (IOException e) {
            Log.error("Could not " + action, e);
        }
    }
}
