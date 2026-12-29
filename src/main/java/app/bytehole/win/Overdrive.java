package app.bytehole.win;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Applies or undoes the system-wide Windows tuning in overdrive.ps1, after the usual administrator prompt.
 *
 * <p>Turning it off must never get stuck. The script puts back what it can and Windows' own defaults for the rest;
 * when Windows will not run the script at all, the same settings are put back with plain commands; and either way
 * the record of the old values is set aside afterwards, which is what "off" means.
 */
public final class Overdrive {
    /** How the administrator's work gets done. Tests put their own in its place. */
    interface Admin {
        Elevated.Outcome script(Path output, String... arguments) throws IOException, InterruptedException;

        Elevated.Outcome commands(String commands, Path output) throws IOException, InterruptedException;
    }

    /** Whether Windows still has Overdrive's tuning after the restore file is gone. Tests put their own in its place. */
    interface Traces {
        boolean stillTuned();
    }

    private static final String OK = "bytehole-ok ";
    private static final String FAILED = "bytehole-failed ";
    private static final String HIGH_PERFORMANCE = "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c";
    private static final String BALANCED = "381b4222-f694-41f0-9685-ff5bb260df2e";
    private static final String GUID = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
    private static final String WIFI = "19cbb8fa-5279-450e-9fac-8a3d5fedd0c1 12bbebe6-58d6-4636-95bb-3217ef867c1a";
    private static final String MULTIMEDIA = "HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\Multimedia\\SystemProfile";
    private static final List<String> RULES = List.of("ByteHole (incoming peers)", "Greedy Torrent (incoming peers)");
    private static final String DECLINED = "Nothing changed: the administrator prompt was declined.";
    private static final String NO_ANSWER = "Windows did not answer the administrator prompt in time.";

    private final Path snapshot;
    private final Path marker;
    private final Path folder;
    private final Admin admin;
    private final Traces traces;
    private final String program;
    private volatile boolean busy;
    private volatile String trouble = "";

    public Overdrive(Path dataDir) {
        this(dataDir, new Admin() {
            @Override public Elevated.Outcome script(Path output, String... arguments) throws IOException, InterruptedException {
                return Elevated.run("overdrive.ps1", dataDir, output, arguments);
            }

            @Override public Elevated.Outcome commands(String commands, Path output) throws IOException, InterruptedException {
                return Elevated.runCommands(commands, output);
            }
        }, ProcessHandle.current().info().command().orElse(null), Overdrive::windowsStillTuned);
    }

    Overdrive(Path dataDir, Admin admin, String program) {
        this(dataDir, admin, program, Overdrive::windowsStillTuned);
    }

    Overdrive(Path dataDir, Admin admin, String program, Traces traces) {
        this.snapshot = dataDir.resolve("windows-before.json");
        this.marker = dataDir.resolve("overdrive-applied");
        this.folder = dataDir;
        this.admin = admin;
        this.traces = traces;
        this.program = program;
    }

    /**
     * Overdrive is on while the restore file exists, and also when that file is gone but Windows still has the tuning:
     * the marker left by a successful apply, or the firewall rule Overdrive itself added.
     */
    public boolean isApplied() { return Files.exists(snapshot) || needsNormalRestore(); }

    /** Whether the tuning was set up for a copy of ByteHole in another folder, such as the portable version. Its firewall rule names that copy. */
    public boolean isForAnotherCopy() {
        if (!Files.exists(snapshot) || program == null) return false;
        try {
            return !Files.readString(snapshot).replace("\\\\", "\\").replace("\\u0027", "'").replace("\\u0026", "&").contains(program);
        } catch (IOException e) {
            return false;
        }
    }

    public boolean isBusy() { return busy; }

    /** What went wrong the last time Windows was asked to go back, or nothing. While it says something, a reset is worth offering. */
    public String trouble() { return trouble; }

    /** Runs in the background and reports the outcome as a sentence for the user. */
    public void run(boolean apply, boolean skipScan, Consumer<String> report) { start(apply ? "apply" : "restore", skipScan, report); }

    /**
     * The existing Overdrive button: restore saved values when the record is there, put Windows back to normal when
     * the record is gone but the tuning is still in place, and otherwise turn Overdrive on.
     */
    public void toggle(boolean skipScan, Consumer<String> report) { start(nextMode(), skipScan, report); }

    /** What a click of the Overdrive button should do. */
    String nextMode() {
        if (Files.exists(snapshot)) return "restore";
        if (needsNormalRestore()) return "reset";
        return "apply";
    }

    /** Sets everything Overdrive touches to what Windows ships with, whether or not there is a record of the old values. */
    void reset(Consumer<String> report) { start("reset", false, report); }

    /** The restore file is gone, but Overdrive is still in place, so a click must put Windows back rather than apply again. */
    private boolean needsNormalRestore() {
        return !Files.exists(snapshot) && (Files.exists(marker) || traces.stillTuned());
    }

    private void start(String mode, boolean skipScan, Consumer<String> report) {
        if (busy) return;
        if (!Windows.PRESENT) {
            report.accept("System tuning is only available on Windows.");
            return;
        }
        busy = true;
        Thread.ofVirtual().start(() -> {
            try {
                report.accept(execute(mode, skipScan));
            } catch (IOException e) {
                Log.error("Overdrive failed", e);
                report.accept("Windows settings were not changed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                busy = false;
            }
        });
    }

    String execute(String mode, boolean skipScan) throws IOException, InterruptedException {
        if (program == null) throw new IOException("cannot find own program path");
        boolean apply = mode.equals("apply");
        long start = System.currentTimeMillis();
        // An account left by an earlier run must not be taken for this one's.
        Files.deleteIfExists(snapshot.resolveSibling(snapshot.getFileName() + ".log"));
        List<String> arguments = new ArrayList<>(List.of("-Mode", mode, "-Snapshot", Elevated.quoted(snapshot), "-Program", Elevated.quoted(program)));
        if (skipScan) arguments.add("-SkipScan");
        Elevated.Outcome ran = admin.script(folder.resolve("overdrive-output.log"), arguments.toArray(String[]::new));
        Log.info("Overdrive " + mode + " exit code " + ran.code() + (ran.said().isEmpty() ? "" : ": " + ran.said()));
        if (ran.code() == Elevated.TIMED_OUT) return NO_ANSWER;
        if (ran.code() == Elevated.DECLINED) return DECLINED;

        // The script's own account beats the exit code: security software can swallow a script and still report success.
        List<String> failed = failures(mode, start);
        if (apply) {
            if (failed == null) return "Overdrive could not be turned on. " + reason(ran.said());
            if (!failed.isEmpty()) return "Windows refused some settings: " + String.join("; ", failed) + ".";
            if (!Files.exists(snapshot)) return "Windows did not run the tuning script, so nothing changed.";
            rememberApplied();
            trouble = "";
            return "Overdrive is on. Windows is tuned for downloads.";
        }
        if (failed == null) {
            // Windows would not run the script: a rule against scripts, or security software. Plain commands need neither.
            Log.info("Overdrive " + mode + " left no account of itself, so the settings go back without the script");
            Elevated.Outcome plain = admin.commands(commands(mode.equals("restore") ? saved() : null, folder.resolve("overdrive-commands.log")),
                    folder.resolve("overdrive-commands.log"));
            Log.info("Overdrive " + mode + " by commands: exit code " + plain.code());
            if (plain.code() == Elevated.TIMED_OUT) return stuck(NO_ANSWER);
            if (plain.code() == Elevated.DECLINED) return stuck(DECLINED);
            failed = plain.said().lines().filter(line -> line.startsWith(FAILED)).map(line -> line.substring(FAILED.length()).strip()).toList();
            if (failed.isEmpty() && plain.said().lines().noneMatch(line -> line.startsWith(OK)))
                return stuck("Windows would not change its settings. " + reason(ran.said()));
        }
        setAside();
        if (Files.exists(snapshot)) return stuck("Windows has its settings back, but ByteHole could not set its record of them aside, so Overdrive still shows as on.");
        forgetApplied();
        if (!failed.isEmpty()) {
            trouble = "Windows kept some settings as they were: " + String.join("; ", failed) + ".";
            return (mode.equals("restore") ? "Overdrive is off. " : "") + trouble;
        }
        trouble = "";
        return mode.equals("restore") ? "Your original Windows settings are back." : "Windows was put back to normal.";
    }

    private String stuck(String why) {
        trouble = why;
        return why;
    }

    /** The first thing Windows said, which is the reason when a script never started. */
    private static String reason(String said) {
        String first = said.lines().map(String::strip).filter(line -> !line.isEmpty()).findFirst().orElse("");
        if (first.isEmpty()) return "Windows stopped the tuning script before it started.";
        return "Windows said: " + (first.length() > 200 ? first.substring(0, 200) + "…" : first);
    }

    /** Overdrive counts as off once its record is out of the way. The script normally does this itself. */
    private void setAside() {
        if (!Files.exists(snapshot)) return;
        try {
            Files.move(snapshot, folder.resolve("windows-before.last.json"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(snapshot);
            } catch (IOException again) {
                Log.info("The Overdrive record could not be set aside: " + again);
            }
        }
    }

    private void rememberApplied() {
        try {
            Files.writeString(marker, "on");
        } catch (IOException e) {
            Log.info("The Overdrive marker could not be written: " + e);
        }
    }

    private void forgetApplied() {
        try {
            Files.deleteIfExists(marker);
        } catch (IOException e) {
            Log.info("The Overdrive marker could not be cleared: " + e);
        }
    }

    /**
     * Overdrive's own firewall rule is the leftover that survives a missing restore file. Seeing it means a click
     * should put Windows back, not apply the tuning again.
     */
    static boolean windowsStillTuned() {
        if (!Windows.PRESENT) return false;
        for (String rule : RULES) {
            try {
                Process process = new ProcessBuilder("netsh", "advfirewall", "firewall", "show", "rule", "name=" + rule)
                        .redirectErrorStream(true).start();
                String said = new String(process.getInputStream().readAllBytes());
                if (!process.waitFor(8, TimeUnit.SECONDS)) {
                    process.destroy();
                    continue;
                }
                if (process.exitValue() == 0 && said.contains(rule)) return true;
            } catch (IOException e) {
                Log.info("Could not tell whether Overdrive's firewall rule is still in place: " + e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    /** The record of the old values, or null when it is missing or unreadable. */
    private Map<?, ?> saved() {
        try {
            return Files.exists(snapshot) && Json.parse(Files.readString(snapshot).replace("\uFEFF", "")) instanceof Map<?, ?> map ? map : null;
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The same work as the script's restore, as one line for cmd.exe: the saved value where there is a usable one,
     * and what Windows ships with otherwise. Each step leaves a line in {@code log} saying whether it worked.
     * The record sits in a folder any program of this user can write to, so only known values are passed on.
     */
    String commands(Map<?, ?> before, Path log) throws IOException {
        if ((log.toString() + program).matches(".*[%\"].*")) throw new IOException("this folder's name has a character Windows commands cannot take");
        String to = " >>\"" + log + "\" 2>&1";
        List<String> steps = new ArrayList<>();
        steps.add("(" + String.join(" & ", RULES.stream().map(rule -> "netsh advfirewall firewall delete rule name=\"" + rule + "\"" + to).toList())
                + " & " + said(OK, "Firewall", log) + ")");

        String level = text(before, "autoTuning").toLowerCase(Locale.ROOT);
        steps.add(step("TCP auto-tuning", "netsh int tcp set global autotuninglevel="
                + (Set.of("disabled", "highlyrestricted", "restricted", "normal", "experimental").contains(level) ? level : "normal"), log));
        String heuristics = text(before, "heuristics").toLowerCase(Locale.ROOT);
        steps.add(step("TCP heuristics", "netsh int tcp set heuristics " + (heuristics.equals("enabled") ? "enabled" : "disabled"), log));
        String rss = text(before, "rss").toLowerCase(Locale.ROOT);
        steps.add(step("Receive side scaling", "netsh int tcp set global rss=" + (rss.equals("disabled") ? "disabled" : "enabled"), log));

        long throttling = before != null && before.get("throttling") instanceof Number n ? n.longValue() & 0xffffffffL : 10;
        steps.add(step("Media throttling", "reg add \"" + MULTIMEDIA + "\" /v NetworkThrottlingIndex /t REG_DWORD /d 0x%08x /f".formatted(throttling), log));

        String plan = text(before, "power");
        if (plan.matches(GUID)) steps.add(step("Power plan", "powercfg /setactive " + plan, log));
        // Without a plan to go back to, only the plan Overdrive chose is changed: any other one is the user's own.
        else steps.add("(powercfg /getactivescheme | find /i \"" + HIGH_PERFORMANCE + "\" >nul && " + step("Power plan", "powercfg /setactive " + BALANCED, log) + ")");

        if (before != null && before.get("wifi") instanceof Number n && n.intValue() >= 0 && n.intValue() <= 3)
            steps.add(step("Wi-Fi power saving", "powercfg /setacvalueindex SCHEME_CURRENT " + WIFI + " " + n.intValue() + to + " && powercfg /setactive SCHEME_CURRENT", log));

        String scan = text(before, "scan");
        if (before == null || !scan.isEmpty()) {
            Set<String> unscanned = new LinkedHashSet<>(List.of(scan, program));
            unscanned.removeIf(path -> !path.matches("(?i)[^\"%]+\\\\javaw?\\.exe"));
            // With another antivirus in charge Defender answers nothing, and then it holds no exception either.
            for (String path : unscanned)
                steps.add(step("Antivirus scan", "powershell.exe -NoProfile -NonInteractive -Command \"$p = " + Elevated.quoted(path)
                        + "; try { Remove-MpPreference -ExclusionProcess $p -ErrorAction Stop } catch { if (@((Get-MpPreference).ExclusionProcess) -contains $p) { exit 1 } }\"", log));
        }
        return String.join(" & ", steps);
    }

    private static String step(String name, String command, Path log) {
        return "(" + command + " >>\"" + log + "\" 2>&1 && " + said(OK, name, log) + " || " + said(FAILED, name, log) + ")";
    }

    private static String said(String mark, String name, Path log) { return "(>>\"" + log + "\" echo " + mark + name + ")"; }

    private static String text(Map<?, ?> before, String key) {
        return before != null && before.get(key) instanceof String value ? value : "";
    }

    /** The steps that failed in the run that began at {@code start}, or null when it left no account of itself. */
    private List<String> failures(String mode, long start) {
        Path log = snapshot.resolveSibling(snapshot.getFileName() + ".log");
        try {
            if (!Files.exists(log) || Files.getLastModifiedTime(log).toMillis() < start - 2000) return null;
            if (!(Json.parse(Files.readString(log).replace("\uFEFF", "")) instanceof Map<?, ?> said) || !mode.equals(said.get("mode"))) return null;
            return said.get("failed") instanceof List<?> steps ? steps.stream().map(String::valueOf).toList() : List.of();
        } catch (IOException | IllegalArgumentException e) {
            Log.info("The Overdrive log is unreadable: " + e);
            return null;
        }
    }
}
