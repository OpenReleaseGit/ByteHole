package app.bytehole.win;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.core.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OverdriveTest {
    private static final String PROGRAM = "C:\\Program Files\\ByteHole\\runtime\\bin\\javaw.exe";
    private static final String BEFORE = "\uFEFF{\"autoTuning\":\"Restricted\",\"heuristics\":\"Enabled\",\"rss\":\"Disabled\",\"throttling\":4294967295,"
            + "\"wifi\":3,\"power\":\"a1841308-3541-4fab-bc81-f71556f20b4a\",\"scan\":\"C:\\\\Old\\\\runtime\\\\bin\\\\javaw.exe\",\"program\":\"C:\\\\Old\\\\runtime\\\\bin\\\\javaw.exe\"}";

    @TempDir Path data;
    private final List<String> asked = new ArrayList<>();

    /** Windows as the test wants it to behave: what the script does, and what the plain commands do. */
    private interface Script { Elevated.Outcome run(String mode) throws IOException; }

    private Overdrive overdrive(Script script, Elevated.Outcome commands) {
        return new Overdrive(data, new Overdrive.Admin() {
            @Override public Elevated.Outcome script(Path output, String... arguments) throws IOException {
                asked.add("script " + String.join(" ", arguments));
                return script.run(arguments[1]);
            }

            @Override public Elevated.Outcome commands(String line, Path output) {
                asked.add("commands " + line);
                return commands;
            }
        }, PROGRAM);
    }

    private Path snapshot() { return data.resolve("windows-before.json"); }

    private Elevated.Outcome account(String mode, boolean clear, String... failed) throws IOException {
        Files.writeString(data.resolve("windows-before.json.log"), "\uFEFF" + Json.write(Map.of("mode", mode, "done", List.of("Firewall"), "failed", List.of(failed))));
        if (clear) Files.deleteIfExists(snapshot());
        return new Elevated.Outcome(failed.length == 0 ? 0 : 1, "");
    }

    @Test
    void turnsOffWhenTheScriptPutEverythingBack() throws Exception {
        Files.writeString(snapshot(), BEFORE);
        Overdrive overdrive = overdrive(mode -> account(mode, true), null);
        assertEquals("Your original Windows settings are back.", overdrive.execute("restore", false));
        assertFalse(overdrive.isApplied());
        assertEquals("", overdrive.trouble());
        assertEquals(List.of("script -Mode restore -Snapshot '" + snapshot() + "' -Program '" + PROGRAM + "'"), asked);
    }

    @Test
    void turnsOffEvenWhenWindowsRefusedSomeSettings() throws Exception {
        Files.writeString(snapshot(), BEFORE);
        // An older script, or one that could not move the record, leaves it where it was.
        Overdrive overdrive = overdrive(mode -> account(mode, false, "Receive side scaling (netsh failed with code 1)"), null);
        assertEquals("Overdrive is off. Windows kept some settings as they were: Receive side scaling (netsh failed with code 1).", overdrive.execute("restore", false));
        assertFalse(overdrive.isApplied());
        assertTrue(Files.exists(data.resolve("windows-before.last.json")));
        assertFalse(overdrive.trouble().isEmpty());
    }

    @Test
    void putsSettingsBackWithPlainCommandsWhenTheScriptNeverStarts() throws Exception {
        Files.writeString(snapshot(), BEFORE);
        Overdrive overdrive = overdrive(mode -> new Elevated.Outcome(1, "File overdrive.ps1 cannot be loaded because running scripts is disabled on this system."),
                new Elevated.Outcome(0, "Ok.\r\nbytehole-ok Firewall\r\nbytehole-ok TCP auto-tuning\r\nAccess is denied.\r\nbytehole-failed Media throttling\r\n"));
        assertEquals("Overdrive is off. Windows kept some settings as they were: Media throttling.", overdrive.execute("restore", false));
        assertFalse(overdrive.isApplied());
        assertEquals(2, asked.size());
        assertTrue(asked.get(1).startsWith("commands (netsh advfirewall firewall delete rule name=\"ByteHole (incoming peers)\""), asked.get(1));
        assertTrue(asked.get(1).contains("autotuninglevel=restricted"), asked.get(1));
    }

    @Test
    void staysOnAndOffersAResetWhenNothingCouldRun() throws Exception {
        Files.writeString(snapshot(), BEFORE);
        Overdrive declined = overdrive(mode -> new Elevated.Outcome(1, ""), new Elevated.Outcome(Elevated.DECLINED, ""));
        assertEquals("Nothing changed: the administrator prompt was declined.", declined.execute("restore", false));
        assertTrue(declined.isApplied());
        assertFalse(declined.trouble().isEmpty());

        Overdrive refused = overdrive(mode -> new Elevated.Outcome(1, "\r\n  The script was blocked by your antivirus software.\r\nAt line:1"), new Elevated.Outcome(1, ""));
        assertEquals("Windows would not change its settings. Windows said: The script was blocked by your antivirus software.", refused.execute("restore", false));
        assertTrue(refused.isApplied());
    }

    @Test
    void aDeclinedPromptChangesNothing() throws Exception {
        Files.writeString(snapshot(), BEFORE);
        Overdrive overdrive = overdrive(mode -> new Elevated.Outcome(Elevated.DECLINED, ""), null);
        assertEquals("Nothing changed: the administrator prompt was declined.", overdrive.execute("restore", false));
        assertTrue(overdrive.isApplied());
        assertEquals("", overdrive.trouble());
        assertEquals(1, asked.size());
    }

    private static final String MISSING = "Overdrive is off. The record of your old settings was missing, so Windows has its standard settings back";

    @Test
    void saysSoWhenTheRecordWasMissing() throws Exception {
        Files.writeString(data.resolve("overdrive-applied"), "on");
        Overdrive scripted = overdrive(mode -> account(mode, true), null);
        assertEquals(MISSING + ".", scripted.execute("restore", false));

        Overdrive blocked = overdrive(mode -> new Elevated.Outcome(1, ""), new Elevated.Outcome(0, "bytehole-ok Firewall\r\nbytehole-ok Power plan: Power saver\r\n"));
        assertEquals(MISSING + " and the Power saver plan.", blocked.execute("restore", false));
        assertTrue(asked.getLast().contains("autotuninglevel=normal"), asked.getLast());

        // A file that cannot be read is no better than none.
        Files.writeString(snapshot(), "{\"autoTuning\":");
        assertEquals(MISSING + ".", overdrive(mode -> account(mode, true), null).execute("restore", false));
    }

    @Test
    void aLostRecordComesBackFromTheCopy() throws Exception {
        String printed = "\r\nHKEY_LOCAL_MACHINE\\SOFTWARE\\ByteHole\r\n    OverdriveBefore    REG_SZ    "
                + java.util.Base64.getEncoder().encodeToString(BEFORE.substring(1).getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\r\n\r\n";
        assertEquals(BEFORE.substring(1), Overdrive.decoded(printed));
        assertEquals(null, Overdrive.decoded("ERROR: The system was unable to find the specified registry key or value."));

        Overdrive overdrive = new Overdrive(data, new Overdrive.Admin() {
            @Override public Elevated.Outcome script(Path output, String... arguments) { return new Elevated.Outcome(1, ""); }

            @Override public Elevated.Outcome commands(String line, Path output) {
                asked.add(line);
                return new Elevated.Outcome(0, "bytehole-ok Firewall\n");
            }
        }, PROGRAM, new Overdrive.Traces() {
            @Override public boolean stillTuned() { return true; }

            @Override public String copy() { return Overdrive.decoded(printed); }
        });
        assertEquals("restore", overdrive.nextMode());
        assertEquals("Your original Windows settings are back.", overdrive.execute("restore", false));
        assertTrue(asked.getFirst().contains("autotuninglevel=restricted"), asked.getFirst());
    }

    @Test
    void asksWindowsOnceNotEveryTimeTheWindowDoes() {
        int[] times = {0};
        Overdrive overdrive = new Overdrive(data, null, PROGRAM, () -> ++times[0] > 0);
        for (int i = 0; i < 5; i++) assertTrue(overdrive.isApplied());
        assertEquals(1, times[0]);
    }

    @Test
    void remembersAnApplyThatPartlyFailed() throws Exception {
        Overdrive overdrive = overdrive(mode -> {
            Files.writeString(snapshot(), BEFORE);
            return account(mode, false, "Network load spread over CPU cores (netsh failed with code 1)");
        }, null);
        overdrive.execute("apply", false);
        Files.delete(snapshot());
        assertTrue(overdrive.isApplied());
    }

    @Test
    void saysWhyItCouldNotTurnOn() throws Exception {
        Overdrive overdrive = overdrive(mode -> new Elevated.Outcome(1, "A positional parameter cannot be found that accepts argument 'Files'."), null);
        assertEquals("Overdrive could not be turned on. Windows said: A positional parameter cannot be found that accepts argument 'Files'.", overdrive.execute("apply", true));
        assertEquals(1, asked.size());
        assertTrue(asked.getFirst().endsWith("-SkipScan"), asked.getFirst());

        Overdrive quiet = overdrive(mode -> new Elevated.Outcome(0, ""), null);
        assertEquals("Overdrive could not be turned on. Windows stopped the tuning script before it started.", quiet.execute("apply", false));

        Overdrive works = overdrive(mode -> {
            Files.writeString(snapshot(), BEFORE);
            return account(mode, false);
        }, null);
        assertEquals("Overdrive is on. Windows is tuned for downloads.", works.execute("apply", false));
        assertTrue(works.isApplied());
        assertEquals("restore", works.nextMode());
    }

    @Test
    void aMissingRecordStillPutsWindowsBackWhenOverdriveWasOn() throws Exception {
        Files.writeString(data.resolve("overdrive-applied"), "on");
        Overdrive marked = overdrive(mode -> account(mode, true), null);
        assertTrue(marked.isApplied());
        assertEquals("restore", marked.nextMode());
        assertEquals(MISSING + ".", marked.execute(marked.nextMode(), false));
        assertFalse(marked.isApplied());
        assertEquals("apply", marked.nextMode());
        assertTrue(asked.getFirst().contains("-Mode restore"), asked.getFirst());

        asked.clear();
        Overdrive leftover = new Overdrive(data, new Overdrive.Admin() {
            @Override public Elevated.Outcome script(Path output, String... arguments) throws IOException {
                asked.add("script " + String.join(" ", arguments));
                return account(arguments[1], true);
            }

            @Override public Elevated.Outcome commands(String line, Path output) {
                asked.add("commands " + line);
                return new Elevated.Outcome(0, "bytehole-ok Firewall\n");
            }
        }, PROGRAM, () -> true);
        assertTrue(leftover.isApplied());
        assertEquals("restore", leftover.nextMode());
        leftover.execute(leftover.nextMode(), false);
        assertTrue(asked.getFirst().contains("-Mode restore"), asked.getFirst());
        assertFalse(asked.getFirst().contains("-Mode apply"), asked.getFirst());
    }

    @Test
    void turnsOnWhenTheRecordIsGoneAndNothingOfOverdriveRemains() {
        Overdrive overdrive = overdrive(mode -> null, null);
        assertFalse(overdrive.isApplied());
        assertEquals("apply", overdrive.nextMode());
    }

    @Test
    void plainCommandsUseSavedValuesOnlyWhenTheyAreKnownOnes() throws Exception {
        Overdrive overdrive = overdrive(mode -> null, null);
        Path log = Path.of("C:\\Users\\Tom's PC\\AppData\\Local\\ByteHoleData\\overdrive-commands.log");

        String saved = overdrive.commands((Map<?, ?>) Json.parse(BEFORE.substring(1)), log);
        assertTrue(saved.contains("netsh int tcp set global autotuninglevel=restricted >>\"" + log + "\" 2>&1 && (>>\"" + log + "\" echo bytehole-ok TCP auto-tuning)"
                + " || (>>\"" + log + "\" echo bytehole-failed TCP auto-tuning)"), saved);
        assertTrue(saved.contains("netsh int tcp set heuristics enabled "), saved);
        assertTrue(saved.contains("rss=disabled "), saved);
        assertTrue(saved.contains("/v NetworkThrottlingIndex /t REG_DWORD /d 0xffffffff /f"), saved);
        assertTrue(saved.contains("powercfg /setactive a1841308-3541-4fab-bc81-f71556f20b4a "), saved);
        assertTrue(saved.contains("12bbebe6-58d6-4636-95bb-3217ef867c1a 3 "), saved);
        assertTrue(saved.contains("$p = 'C:\\Old\\runtime\\bin\\javaw.exe'; try { Remove-MpPreference"), saved);
        assertTrue(saved.contains("$p = '" + PROGRAM + "'"), saved);

        // The record sits where any program can write, so nothing in it may reach the command line as it is.
        Map<String, Object> forged = Map.of("autoTuning", "normal & del C:\\*", "heuristics", "enabled\" & calc", "rss", "x", "throttling", "1 & calc",
                "wifi", 99, "power", "SCHEME_MIN & calc", "scan", "C:\\x\\javaw.exe\" & calc");
        String safe = overdrive.commands(forged, log);
        assertFalse(safe.contains("calc") || safe.contains("del "), safe);
        assertTrue(safe.contains("autotuninglevel=normal ") && safe.contains("heuristics disabled ") && safe.contains("rss=enabled ") && safe.contains("/d 0x0000000a /f"), safe);
        assertFalse(safe.contains("setacvalueindex"), safe);

        String none = overdrive.commands(null, log);
        assertTrue(none.contains("(powercfg /getactivescheme | find /i \"8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c\" >nul && (powercfg /setactive a1841308-3541-4fab-bc81-f71556f20b4a "), none);
        assertTrue(none.contains("|| (powercfg /setactive 381b4222-f694-41f0-9685-ff5bb260df2e "), none);
        assertTrue(none.contains("Remove-MpPreference"), none);
        assertFalse(none.contains("setacvalueindex"), none);

        // Overdrive's own values, recorded by an older version after the first record was lost, are not anyone's original ones.
        Map<String, Object> own = Map.of("power", "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c", "throttling", 4294967295L);
        assertTrue(overdrive.commands(own, log).contains("/d 0x0000000a /f"));
        assertFalse(overdrive.commands(own, log).contains("/setactive 8c5e7fda"));
        Map<String, Object> theirs = Map.of("power", "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c", "throttling", 4294967295L, "checked", true);
        assertTrue(overdrive.commands(theirs, log).contains("/setactive 8c5e7fda") && overdrive.commands(theirs, log).contains("/d 0xffffffff /f"));

        // cmd.exe would end the block at a closing bracket in what it is told to echo.
        for (String all : List.of(saved, none)) assertFalse(all.matches(".*echo [^)]*\\([^)]*\\).*"), all);

        assertThrows(IOException.class, () -> overdrive.commands(null, Path.of("C:\\100%\\overdrive-commands.log")));
    }

    @Test
    void readsWhatWindowsPowerShellWrote() throws Exception {
        Path output = data.resolve("overdrive-output.log");
        Files.write(output, "\uFEFFrunning scripts is disabled\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_16LE));
        assertEquals("running scripts is disabled", Elevated.read(output));
        Files.writeString(output, "bytehole-ok Firewall\r\n");
        assertEquals("bytehole-ok Firewall", Elevated.read(output));
        assertEquals("", Elevated.read(data.resolve("missing.log")));
    }
}
