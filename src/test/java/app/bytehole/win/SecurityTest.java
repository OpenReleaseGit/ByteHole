package app.bytehole.win;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecurityTest {
    @TempDir Path temp;

    @Test
    void locksAFileWithoutAMomentUnprotected() {
        List<String> log = new ArrayList<>();
        boolean[] writing = {true};
        FolderGuard guard = new FolderGuard((path, locked) -> {
            if (locked && writing[0]) return null;
            log.add("open " + locked);
            return () -> log.add("close " + locked);
        });
        Path file = temp.resolve("a");
        guard.protect(Set.of(file), Set.of(file));
        assertEquals(List.of("open false"), log);           // still being written to: protected, not locked yet
        writing[0] = false;
        guard.protect(Set.of(file), Set.of(file));
        guard.protect(Set.of(file), Set.of(file));
        assertEquals(List.of("open false", "open true", "close false"), log);
        guard.protect(Set.of(file), Set.of());
        assertEquals(List.of("open false", "open true", "close false", "open false", "close true"), log);
        guard.close();
        assertEquals("close false", log.getLast());
    }

    @Test
    void remembersEveryBlockedFolderUntilItIsUndone() throws Exception {
        List<String> commands = new ArrayList<>();
        int[] code = {0};
        ProgramBlock block = new ProgramBlock(temp, command -> {
            commands.add(String.join(" ", command));
            return code[0];
        });
        Path one = Files.createDirectory(temp.resolve("one")), two = Files.createDirectory(temp.resolve("two"));
        assertTrue(block.block(one));
        assertTrue(block.block(one));
        assertTrue(block.block(two));
        assertEquals("icacls.exe " + one + " /deny *S-1-1-0:(OI)(IO)(X) /q", commands.getFirst());
        assertEquals(Set.of(one.toString(), two.toString()), new ProgramBlock(temp).blocked());
        code[0] = 5;
        assertFalse(block.unblockAll());
        assertEquals(2, block.blocked().size());
        code[0] = 0;
        assertTrue(block.unblockAll());
        assertTrue(block.blocked().isEmpty());
    }

    @Test
    void unlocksOnlyFoldersThatAreNoLongerUsed() throws Exception {
        List<String> commands = new ArrayList<>();
        int[] code = {0};
        FolderLock lock = new FolderLock(temp, "ByteHole.exe", command -> {
            commands.add(String.join(" ", command));
            return code[0];
        });
        Path one = Files.createDirectory(temp.resolve("one")), two = Files.createDirectory(temp.resolve("two"));
        assertTrue(lock.lock(one));
        assertTrue(lock.lock(two));
        assertTrue(lock.unlock(two::equals));
        assertEquals(List.of("ByteHole.exe --lock " + one, "ByteHole.exe --lock " + two, "ByteHole.exe --unlock " + one), commands);
        code[0] = 1;
        assertFalse(lock.unlock(folder -> false));
        assertEquals(Set.of(two.toString()), lock.locked());
        code[0] = 0;
        assertTrue(lock.unlock(folder -> false));
        assertTrue(lock.locked().isEmpty());
    }

    @Test
    void marksFilesAndKeepsTheirDate() throws Exception {
        Path file = Files.writeString(Files.createDirectories(temp.resolve("pack/sub")).resolve("setup.exe"), "x");
        UserDefinedFileAttributeView view = Files.getFileAttributeView(file, UserDefinedFileAttributeView.class);
        Assumptions.assumeTrue(view != null);
        FileTime date = FileTime.from(Instant.parse("2020-01-02T03:04:05Z"));
        Files.setLastModifiedTime(file, date);
        InternetMark.put(temp.resolve("pack"));
        ByteBuffer text = ByteBuffer.allocate(view.size(InternetMark.NAME));
        view.read(InternetMark.NAME, text);
        assertEquals("[ZoneTransfer]\r\nZoneId=3\r\n", new String(text.array(), StandardCharsets.US_ASCII));
        assertEquals(date, Files.getLastModifiedTime(file));
    }

    @Test
    void readsDefenderEvents() throws Exception {
        String event = "<Event xmlns='http://schemas.microsoft.com/win/2004/08/events/event'><System><EventID>1117</EventID>"
                + "<TimeCreated SystemTime='2026-12-26T15:00:01.1234567Z'/></System><EventData><Data Name='Threat Name'>Trojan:Win32/Test &amp; more</Data>"
                + "<Data Name='Path'>%s</Data></EventData></Event>\r\n";
        List<DefenderWatch.Finding> found = DefenderWatch.parse("\uFEFF"
                + event.formatted("containerfile:_/d/Byte; Hole/a.zip; file:_/d/Byte; Hole/a.zip-&gt;in/setup.exe; file:_/d/b.exe")
                + event.formatted("regkey:_HKCU@S-1-5\\Software"));
        assertEquals(1, found.size());
        assertEquals("Trojan:Win32/Test & more", found.getFirst().threat());
        assertEquals(Instant.parse("2026-12-26T15:00:01.1234567Z"), found.getFirst().at());
        assertEquals(List.of(Path.of("/d/Byte; Hole/a.zip"), Path.of("/d/b.exe")), found.getFirst().files());
        assertTrue(DefenderWatch.parse("").isEmpty());
    }

    @Test
    void quotesTheAdministratorCommand() {
        String script = Elevated.script(Path.of("/data/it's here/x.ps1"), Path.of("/data/it's here/x.log"), "-Folder", Elevated.quoted("D:\\Tom's"));
        assertEquals("$global:LASTEXITCODE = 1; try { & '/data/it''s here/x.ps1' -Folder 'D:\\Tom''s' *> '/data/it''s here/x.log' }"
                + " catch { [string]$_ >> '/data/it''s here/x.log' }; exit $LASTEXITCODE", script);
        String command = Elevated.asAdministrator("powershell.exe", "-NoProfile -Command \"" + script + "\"");
        // Java passes a double quote on to Windows as it is, where it would end the argument early and split a path at its spaces.
        assertFalse(command.contains("\""), command);
        assertTrue(command.contains("-ArgumentList ('-NoProfile -Command ' + $q + '$global:LASTEXITCODE = 1; try { & ''/data/it''''s here/x.ps1'' -Folder"), command);
        assertTrue(command.endsWith("exit $LASTEXITCODE' + $q + ''); exit $p.ExitCode } catch { exit 5 }"), command);
    }
}
