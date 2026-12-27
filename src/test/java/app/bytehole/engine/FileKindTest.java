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
    void onlyOffersToPlayWhatIsMostlyVideo() {
        assertEquals(0, FileKind.playFile(files("Film.2024.1080p.mkv", 4e9, "Film.srt", 9e4, "poster.jpg", 2e5)));
        assertEquals(2, FileKind.playFile(files("S01E01.mkv", 1e9, "S01E02.mkv", 1e9, "S01E03.mkv", 1.2e9, "info.nfo", 500)));
        // A sample library, an album and a game are not something to watch, even with a clip or two inside.
        assertEquals(-1, FileKind.playFile(files("Voyager Guitar/Samples/A1.wav", 4e8, "Voyager Guitar/Samples/A2.ogg", 3e8, "Voyager Guitar/Voyager.nki", 5e6)));
        assertEquals(-1, FileKind.playFile(files("01 Intro.flac", 3e7, "02 Song.flac", 4e7, "cover.jpg", 1e5)));
        assertEquals(-1, FileKind.playFile(files("setup.exe", 9e9, "data.bin", 4e10, "trailer.mp4", 2e8)));
        assertEquals(-1, FileKind.playFile(files()));
    }

    @Test
    void choosesWhatToPlayFromTheFilesBeingDownloaded() {
        List<FileView> files = new ArrayList<>(files("Film.mkv", 4e9, "Extras/Making of.mp4", 5e8, "Soundtrack.zip", 6e9));
        assertEquals(-1, FileKind.playFile(files));
        files.set(2, new FileView(2, "Soundtrack.zip", (long) 6e9, 0, false, false));
        assertEquals(0, FileKind.playFile(files));
        files.set(0, new FileView(0, "Film.mkv", (long) 4e9, 0, false, false));
        assertEquals(1, FileKind.playFile(files));
    }

    @Test
    void sortsByWhatTakesTheMostRoom() {
        assertEquals("Videos", FileKind.mostly(files("a.mkv", 2e9, "b.jpg", 1e5, "c.txt", 10)).folder);
        assertEquals("Music", FileKind.mostly(files("1.flac", 3e7, "2.flac", 3e7, "clip.mp4", 5e7)).folder);
        assertEquals("Other", FileKind.mostly(files("data.xyz", 5)).folder);
    }
}
