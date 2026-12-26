package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import app.bytehole.engine.TorrentView.FileView;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FileKindTest {
    private static List<FileView> files(Object... namesAndSizes) {
        List<FileView> files = new ArrayList<>();
        for (int i = 0; i < namesAndSizes.length; i += 2) {
            files.add(new FileView(i / 2, (String) namesAndSizes[i], ((Number) namesAndSizes[i + 1]).longValue(), 0, true, false));
        }
        return files;
    }

    @Test
    void flagsProgramsPosingAsMedia() {
        assertEquals(Set.of(0), FileKind.suspect("Some.Film.2024.1080p.WEB-DL", files("Some.Film.2024.1080p.exe", 5e6)).files());
        assertEquals(Set.of(1), FileKind.suspect("Holiday", files("film.mkv", 2e9, "codec/Setup.exe", 1e6)).files());
        assertEquals(Set.of(0), FileKind.suspect("Report", files("report.pdf.exe", 1e6)).files());
        assertEquals(Set.of(0), FileKind.suspect("Song", files("song.mp3 .scr", 1e6)).files());
        assertNotNull(FileKind.suspect("Film 720p", files("film.mkv", 2e9, "Password.txt", 100)));
    }

    @Test
    void leavesHonestTorrentsAlone() {
        assertNull(FileKind.suspect("Ubuntu 26.10", files("ubuntu-26.10-desktop-amd64.iso", 6e9)));
        assertNull(FileKind.suspect("LibreOffice for Windows", files("LibreOffice_26.2_Win_x86-64.msi", 4e8, "readme.txt", 900)));
        assertNull(FileKind.suspect("Installer 1.2.3", files("app-1.2.3.exe", 4e8)));
        assertNull(FileKind.suspect("Sintel 1080p", files("sintel.mkv", 1e9, "sintel.srt", 9e4, "poster.jpg", 9e4)));
    }

    @Test
    void sortsByWhatTakesTheMostRoom() {
        assertEquals("Videos", FileKind.mostly(files("a.mkv", 2e9, "b.jpg", 1e5, "c.txt", 10)).folder);
        assertEquals("Music", FileKind.mostly(files("1.flac", 3e7, "2.flac", 3e7, "clip.mp4", 5e7)).folder);
        assertEquals("Other", FileKind.mostly(files("data.xyz", 5)).folder);
    }
}
