package app.bytehole.win;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Applies or undoes the system-wide Windows tuning in overdrive.ps1, after the usual administrator prompt.
 * The old values are kept in a file, with a copy in a part of the registry only administrators can change.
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

    /** What Windows still has of Overdrive after the restore file is gone. Tests put their own in its place. */
    interface Traces {
        boolean stillTuned();

        /** The copy of the record that the script keeps in the registry, or null. */
        default String copy() { return null; }
    }

    private static final Traces WINDOWS = new Traces() {
        @Override public boolean stillTuned() { return windowsStillTuned(); }

        @Override public String copy() { return registryCopy(); }
    };

    private static final String OK = "bytehole-ok ";
    private static final String FAILED = "bytehole-failed ";
    private static final String HIGH_PERFORMANCE = "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c";
    private static final String POWER_SAVER = "a1841308-3541-4fab-bc81-f71556f20b4a";
    private static final String BALANCED = "381b4222-f694-41f0-9685-ff5bb260df2e";
    private static final String GUID = "[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
    private static final String WIFI = "19cbb8fa-5279-450e-9fac-8a3d5fedd0c1 12bbebe6-58d6-4636-95bb-3217ef867c1a";
    private static final String MULTIMEDIA = "HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion\\Multimedia\\SystemProfile";
    private static final String COPY = "\"HKLM\\SOFTWARE\\ByteHole\" /v OverdriveBefore";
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
    /** What {@link Traces} said last. Asking starts other programs, and the window asks whether Overdrive is on twice a second. */
    private volatile boolean leftovers;
    private volatile String trouble = "";

    public Overdrive(Path dataDir) {
        this(dataDir, new Admin() {
            @Override public Elevated.Outcome script(Path output, String... arguments) throws IOException, InterruptedException {
                return Elevated.run("overdrive.ps1", dataDir, output, arguments);
            }

            @Override public Elevated.Outcome commands(String commands, Path output) throws IOException, InterruptedException {
                return Elevated.runCommands(commands, output);
            }
        }, ProcessHandle.current().info().command().orElse(null), WINDOWS, Thread::startVirtualThread);
    }

    Overdrive(Path dataDir, Admin admin, String program) {
        this(dataDir, admin, program, WINDOWS);
    }

    Overdrive(Path dataDir, Admin admin, String program, Traces traces) { this(dataDir, admin, program, traces, Runnable::run); }

    private Overdrive(Path dataDir, Admin admin, String program, Traces traces, Consumer<Runnable> starter) {
        this.snapshot = dataDir.resolve("windows-before.json");
        this.marker = dataDir.resolve("overdrive-applied");
        this.folder = dataDir;
        this.admin = admin;
        this.traces = traces;
        this.program = program;
        starter.accept(() -> leftovers = traces.stillTuned());
    }

    /**
     * Overdrive is on while the restore file exists, and also when that file is gone but Windows still has the tuning:
     * the marker an apply leaves, the copy of the record, or the firewall rule Overdrive itself added.
     */
    public boolean isApplied() { return Files.exists(snapshot) || Files.exists(marker) || leftovers; }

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

    /** What went wrong the last time Windows was asked to go back, or nothing. */
    public String trouble() { return trouble; }

    /** Runs in the background and reports the outcome as a sentence for the user. */
    public void run(boolean apply, boolean skipScan, Consumer<String> report) { start(apply ? "apply" : "restore", skipScan, report); }

    /**
     * The Overdrive button: put Windows back while any of the tuning is in place, with or without the record of the
     * old values, and otherwise turn Overdrive on.
     */
    public void toggle(boolean skipScan, Consumer<String> report) { start(nextMode(), skipScan, report); }

    /** What a click of the Overdrive button should do. */
    String nextMode() { return isApplied() ? "restore" : "apply"; }

    private void start(String mode, boolean skipScan, Consumer<String> report) {
        if (busy) return;
        if (!Windows.PRESENT) {
            report.accept("System tuning is only available on Windows.");
            return;
        }
        busy = true;
        Thread.ofVirtual().start(() -> {
            try {
                String outcome = execute(mode, skipScan);
                leftovers = traces.stillTuned();
                report.accept(outcome);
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
        Map<?, ?> before = apply ? null : saved();
        // An account left by an earlier run must not be taken for this one's.
        Files.deleteIfExists(snapshot.resolveSibling(snapshot.getFileName() + ".log"));
        List<String> arguments = new ArrayList<>(List.of("-Mode", mode, "-Snapshot", Elevated.quoted(snapshot), "-Program", Elevated.quoted(program)));
        if (skipScan) arguments.add("-SkipScan");
        Elevated.Outcome ran = admin.script(folder.resolve("overdrive-output.log"), arguments.toArray(String[]::new));
        Log.info("Overdrive " + mode + " exit code " + ran.code() + (ran.said().isEmpty() ? "" : ": " + ran.said()));
        if (ran.code() == Elevated.TIMED_OUT) return NO_ANSWER;
        if (ran.code() == Elevated.DECLINED) return DECLINED;

        // The script's own account beats the exit code: security software can swallow a script and still report success.
        Account account = account(mode, start);
        List<String> done = account == null ? List.of() : account.done();
        List<String> failed = account == null ? null : account.failed();
        if (apply) {
            // Even when Windows refused some of it, the rest is in place and has to be put back one day.
            if (Files.exists(snapshot)) rememberApplied();
            if (failed == null) return "Overdrive could not be turned on. " + reason(ran.said());
            if (!failed.isEmpty()) return "Windows refused some settings: " + String.join("; ", failed) + ".";
            if (!Files.exists(snapshot)) return "Windows did not run the tuning script, so nothing changed.";
            trouble = "";
            return "Overdrive is on. Windows is tuned for downloads.";
        }
        if (failed == null) {
            // Windows would not run the script: a rule against scripts, or security software. Plain commands need neither.
            Log.info("Overdrive " + mode + " left no account of itself, so the settings go back without the script");
            Elevated.Outcome plain = admin.commands(commands(before, folder.resolve("overdrive-commands.log")),
                    folder.resolve("overdrive-commands.log"));
            Log.info("Overdrive " + mode + " by commands: exit code " + plain.code());
            if (plain.code() == Elevated.TIMED_OUT) return stuck(NO_ANSWER);
            if (plain.code() == Elevated.DECLINED) return stuck(DECLINED);
            failed = plain.said().lines().filter(line -> line.startsWith(FAILED)).map(line -> line.substring(FAILED.length()).strip()).toList();
            done = plain.said().lines().filter(line -> line.startsWith(OK)).map(line -> line.substring(OK.length()).strip()).toList();
            if (failed.isEmpty() && done.isEmpty())
                return stuck("Windows would not change its settings. " + reason(ran.said()));
        }
        setAside();
        if (Files.exists(snapshot)) return stuck("Windows has its settings back, but ByteHole could not set its record of them aside, so Overdrive still shows as on.");
        forgetApplied();
        if (!failed.isEmpty()) {
            trouble = "Windows kept some settings as they were: " + String.join("; ", failed) + ".";
            return "Overdrive is off. " + trouble;
        }
        trouble = "";
        if (before != null) return "Your original Windows settings are back.";
        return "Overdrive is off. The record of your old settings was missing, so Windows has its standard settings back"
                + (done.contains("Power plan: Power saver") ? " and the Power saver plan." : ".");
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

    /** The copy of the record, as reg.exe prints it: base64 in the last column. */
    private static String registryCopy() {
        if (!Windows.PRESENT) return null;
        try {
            Process process = new ProcessBuilder("reg", "query", "HKLM\\SOFTWARE\\ByteHole", "/v", "OverdriveBefore").redirectErrorStream(true).start();
            String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            return process.waitFor() == 0 ? decoded(said) : null;
        } catch (IOException e) {
            Log.info("Could not look for the copy of the Overdrive record: " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    static String decoded(String said) {
        Matcher line = Pattern.compile("OverdriveBefore\\s+REG_SZ\\s+([A-Za-z0-9+/=]+)").matcher(said);
        if (!line.find()) return null;
        try {
            return new String(Base64.getDecoder().decode(line.group(1)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The copy of the record and Overdrive's own firewall rule both survive a missing restore file. Seeing either
     * means a click should put Windows back, not apply the tuning again.
     */
    private static boolean windowsStillTuned() {
        if (!Windows.PRESENT) return false;
        if (registryCopy() != null) return true;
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

    /** The record of the old values: the file, or else its copy, or null when neither can be read. */
    private Map<?, ?> saved() {
        try {
            if (Files.exists(snapshot) && parsed(Files.readString(snapshot)) instanceof Map<?, ?> map) return map;
        } catch (IOException e) {
            Log.info("The Overdrive record is unreadable: " + e);
        }
        return parsed(traces.copy());
    }

    private static Map<?, ?> parsed(String record) {
        try {
            return record != null && Json.parse(record.replace("\uFEFF", "")) instanceof Map<?, ?> map ? map : null;
        } catch (IllegalArgumentException e) {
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

        // Older versions could record Overdrive's own values after losing the first record. Both together give that away.
        boolean own = before != null && !Boolean.TRUE.equals(before.get("checked")) && text(before, "power").equalsIgnoreCase(HIGH_PERFORMANCE)
                && before.get("throttling") instanceof Number n && (n.longValue() & 0xffffffffL) == 0xffffffffL;
        long throttling = !own && before != null && before.get("throttling") instanceof Number n ? n.longValue() & 0xffffffffL : 10;
        steps.add(step("Media throttling", "reg add \"" + MULTIMEDIA + "\" /v NetworkThrottlingIndex /t REG_DWORD /d 0x%08x /f".formatted(throttling), log));

        // Without a plan to go back to, only the plan Overdrive chose is changed: any other one is the user's own.
        // Many newer laptops have no Power saver plan, and then Balanced is what Windows ships with.
        String plan = own ? "" : text(before, "power");
        String fallback = "(powercfg /getactivescheme | find /i \"" + HIGH_PERFORMANCE + "\" >nul && "
                + either("powercfg /setactive " + POWER_SAVER, "Power plan: Power saver", step("Power plan: Balanced", "powercfg /setactive " + BALANCED, log), log) + ")";
        steps.add(plan.matches(GUID) ? either("powercfg /setactive " + plan, "Power plan", fallback, log) : fallback);

        // Older records do not name the plan the Wi-Fi value belongs to: it was the one in use before.
        String wifiPlan = text(before, "wifiPlan").matches(GUID) ? text(before, "wifiPlan") : plan;
        if (wifiPlan.matches(GUID) && before.get("wifi") instanceof Number n && n.intValue() >= 0 && n.intValue() <= 3)
            steps.add(step("Wi-Fi power saving", "powercfg /setacvalueindex " + wifiPlan + " " + WIFI + " " + n.intValue() + to + " && powercfg /setactive SCHEME_CURRENT", log));

        String scan = text(before, "scan");
        if (before == null || !scan.isEmpty()) {
            Set<String> unscanned = new LinkedHashSet<>(List.of(scan, program));
            unscanned.removeIf(path -> !path.matches("(?i)[^\"%]+\\\\javaw?\\.exe"));
            // With another antivirus in charge Defender answers nothing, and then it holds no exception either.
            for (String path : unscanned)
                steps.add(step("Antivirus scan", "powershell.exe -NoProfile -NonInteractive -Command \"$p = " + Elevated.quoted(path)
                        + "; try { Remove-MpPreference -ExclusionProcess $p -ErrorAction Stop } catch { if (@((Get-MpPreference).ExclusionProcess) -contains $p) { exit 1 } }\"", log));
        }
        steps.add("(reg query " + COPY + " >nul 2>&1 && " + step("The copy of your old settings", "reg delete " + COPY + " /f", log) + ")");
        return String.join(" & ", steps);
    }

    private static String step(String name, String command, Path log) { return either(command, name, said(FAILED, name, log), log); }

    private static String either(String command, String name, String otherwise, Path log) {
        return "(" + command + " >>\"" + log + "\" 2>&1 && " + said(OK, name, log) + " || " + otherwise + ")";
    }

    private static String said(String mark, String name, Path log) { return "(>>\"" + log + "\" echo " + mark + name + ")"; }

    private static String text(Map<?, ?> before, String key) {
        return before != null && before.get(key) instanceof String value ? value : "";
    }

    private record Account(List<String> done, List<String> failed) {}

    /** What the run that began at {@code start} says it did, or null when it left no account of itself. */
    private Account account(String mode, long start) {
        Path log = snapshot.resolveSibling(snapshot.getFileName() + ".log");
        try {
            if (!Files.exists(log) || Files.getLastModifiedTime(log).toMillis() < start - 2000) return null;
            if (!(Json.parse(Files.readString(log).replace("\uFEFF", "")) instanceof Map<?, ?> said) || !mode.equals(said.get("mode"))) return null;
            return new Account(texts(said.get("done")), texts(said.get("failed")));
        } catch (IOException | IllegalArgumentException e) {
            Log.info("The Overdrive log is unreadable: " + e);
            return null;
        }
    }

    private static List<String> texts(Object list) { return list instanceof List<?> items ? items.stream().map(String::valueOf).toList() : List.of(); }
}
