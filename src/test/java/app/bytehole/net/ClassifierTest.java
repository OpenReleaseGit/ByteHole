package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.net.Classifier.Classification;
import app.bytehole.net.Classifier.Hints;
import app.bytehole.net.Classifier.Platform;
import app.bytehole.net.Classifier.Subtype;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import java.util.List;
import org.junit.jupiter.api.Test;

class ClassifierTest {

    @Test
    void mapsTorznabCategoryRangesAccurately() {
        Classification movie = Classifier.classify(new Hints("Interstellar", List.of(2040), List.of(), "", "prowlarr", 2014));
        assertEquals(Type.VIDEO, movie.type());
        assertEquals(Subtype.MOVIE, movie.subtype());
        assertEquals("Movie", movie.label());
        assertEquals("Movie", movie.sub());

        Classification anime = Classifier.classify(new Hints("Frieren", List.of(5070), List.of(), "", "jackett", 2023));
        assertEquals(Type.VIDEO, anime.type());
        assertEquals(Subtype.ANIME, anime.subtype());
        assertEquals("Anime", anime.label());

        Classification audiobook = Classifier.classify(new Hints("Dune", List.of(3030), List.of(), "", "prowlarr", 0));
        assertEquals(Type.AUDIO, audiobook.type());
        assertEquals(Subtype.AUDIOBOOK, audiobook.subtype());
        assertEquals("Audiobook", audiobook.label());

        Classification pcGame = Classifier.classify(new Hints("Hades II", List.of(4050), List.of(), "", "prowlarr", 2024));
        assertEquals(Type.GAME, pcGame.type());
        assertEquals(Platform.WINDOWS, pcGame.platform());
        assertEquals("PC game", pcGame.label());
        assertEquals("PC", pcGame.sub());

        Classification psGame = Classifier.classify(new Hints("God of War", List.of(1080), List.of(), "", "prowlarr", 2018));
        assertEquals(Type.GAME, psGame.type());
        assertEquals(Platform.PLAYSTATION, psGame.platform());
        assertEquals("PlayStation", psGame.label());
        assertEquals("PlayStation", psGame.sub());

        Classification switchGame = Classifier.classify(new Hints("Metroid Dread", List.of(), List.of("Console/Switch"), "", "prowlarr", 2021));
        assertEquals(Type.GAME, switchGame.type());
        assertEquals(Platform.SWITCH, switchGame.platform());
        assertEquals("Switch", switchGame.label());
        assertEquals("Switch", switchGame.sub());

        Classification macApp = Classifier.classify(new Hints("Transmit 5", List.of(4030), List.of(), "", "prowlarr", 2025));
        assertEquals(Type.SOFTWARE, macApp.type());
        assertEquals(Platform.MACOS, macApp.platform());
        assertEquals("macOS", macApp.label());

        Classification comic = Classifier.classify(new Hints("Saga", List.of(7030), List.of(), "", "prowlarr", 2022));
        assertEquals(Type.BOOK, comic.type());
        assertEquals(Subtype.COMIC, comic.subtype());
        assertEquals("Comic", comic.label());
    }

    @Test
    void handlesRussianAndMultilingualRuTrackerCategories() {
        Classification movie = Classifier.classify(new Hints("Матрица / The Matrix (1999)", List.of(), List.of("Зарубежное кино"), "", "rutracker", 0));
        assertEquals(Type.VIDEO, movie.type());
        assertEquals("Movie", movie.label());
        assertEquals(1999, movie.year());

        Classification anime = Classifier.classify(new Hints("Spirited Away", List.of(), List.of("Аниме (HD Video)"), "", "rutracker", 2001));
        assertEquals(Type.VIDEO, anime.type());
        assertEquals(Subtype.ANIME, anime.subtype());

        Classification pcGame = Classifier.classify(new Hints("Baldur's Gate 3", List.of(), List.of("Игры для PC / RPG"), "", "rutracker", 2023));
        assertEquals(Type.GAME, pcGame.type());
        assertEquals("PC game", pcGame.label());

        Classification switchGame = Classifier.classify(new Hints("Super Mario Bros Wonder", List.of(), List.of("Игры для Nintendo Switch"), "", "rutracker", 2023));
        assertEquals(Type.GAME, switchGame.type());
        assertEquals(Platform.SWITCH, switchGame.platform());
        assertEquals("Switch", switchGame.label());

        Classification linuxOs = Classifier.classify(new Hints("Arch Linux 2026", List.of(), List.of("Операционные системы Linux"), "", "rutracker", 2026));
        assertEquals(Type.SYSTEM, linuxOs.type());
        assertEquals("Linux OS", linuxOs.label());

        Classification winOs = Classifier.classify(new Hints("Windows 11 LTSC", List.of(), List.of("Системы от Microsoft"), "", "rutracker", 2024));
        assertEquals(Type.SYSTEM, winOs.type());
        assertEquals("Windows OS", winOs.label());

        Classification audiobook = Classifier.classify(new Hints("Мастер и Маргарита", List.of(), List.of("Аудиокниги"), "", "rutracker", 0));
        assertEquals(Type.AUDIO, audiobook.type());
        assertEquals("Audiobook", audiobook.label());

        Classification lossless = Classifier.classify(new Hints("Radiohead - OK Computer", List.of(), List.of("Зарубежный рок (lossless)"), "", "rutracker", 1997));
        assertEquals(Type.AUDIO, lossless.type());
        assertEquals("Album", lossless.label());
    }

    @Test
    void handlesInternetArchiveCollections() {
        Classification live = Classifier.classify(new Hints("Grateful Dead Live 1977-05-08", List.of(), List.of("Audio", "etree"), "", "internet-archive", 1977));
        assertEquals(Type.AUDIO, live.type());
        assertEquals(Subtype.LIVE, live.subtype());
        assertEquals("Live music", live.label());

        Classification librivox = Classifier.classify(new Hints("Pride and Prejudice", List.of(), List.of("Audio", "audio", "librivoxaudio"), "", "internet-archive", 1813));
        assertEquals(Type.AUDIO, librivox.type());
        assertEquals(Subtype.AUDIOBOOK, librivox.subtype());

        Classification dosGame = Classifier.classify(new Hints("Doom", List.of(), List.of("PC", "software", "softwarelibrary_msdos_games"), "", "internet-archive", 1993));
        assertEquals(Type.GAME, dosGame.type());
        assertEquals(Platform.RETRO, dosGame.platform());
        assertEquals("Retro game", dosGame.label());
    }

    @Test
    void gatesPlatformsStrictlySoBooksAndMusicNeverFalseTrigger() {
        Classification winBook = Classifier.classify("Programming Windows 5th Edition.pdf");
        assertEquals(Type.BOOK, winBook.type());
        assertEquals(Subtype.EBOOK, winBook.subtype());
        assertEquals(Platform.NONE, winBook.platform());
        assertEquals("eBook", winBook.label());

        Classification macAlbum = Classifier.classify("Fleetwood Mac - Rumours (1977) [FLAC]");
        assertEquals(Type.AUDIO, macAlbum.type());
        assertEquals(Subtype.ALBUM, macAlbum.subtype());
        assertEquals(Platform.NONE, macAlbum.platform());
        assertEquals("Album", macAlbum.label());
        assertEquals(1977, macAlbum.year());

        Classification gameOst = Classifier.classify("Elden Ring Original Soundtrack (2022) [FLAC]");
        assertEquals(Type.AUDIO, gameOst.type());
        assertEquals(Subtype.SOUNDTRACK, gameOst.subtype());
        assertEquals(Platform.NONE, gameOst.platform());
        assertEquals("Soundtrack", gameOst.label());
    }

    @Test
    void classifiesCommonTorrentTitlesAccurately() {
        Classification ubuntu = Classifier.classify(new Hints("Ubuntu 26.04 Desktop amd64", List.of(), List.of(), "https://releases.ubuntu.com/ubuntu-26.04-desktop-amd64.iso.torrent", "ubuntu", 2026));
        assertEquals(Type.SYSTEM, ubuntu.type());
        assertEquals("Linux OS", ubuntu.label());
        assertEquals("Linux", ubuntu.sub());

        Classification winIso = Classifier.classify("Windows 11 Pro 24H2 x64 ISO");
        assertEquals(Type.SYSTEM, winIso.type());
        assertEquals("Windows OS", winIso.label());

        Classification blenderWin = Classifier.classify(new Hints("Blender 5.1.0 - Windows (x86_64)", List.of(), List.of(), "https://f/blender-5.1.0.msi.torrent", "fosstorrents", 2026));
        assertEquals(Type.SOFTWARE, blenderWin.type());
        assertEquals("Windows", blenderWin.label());
        assertEquals("Windows", blenderWin.sub());

        Classification repack = Classifier.classify("Cyberpunk 2077 Ultimate Edition [FitGirl Repack]");
        assertEquals(Type.GAME, repack.type());
        assertEquals("PC game", repack.label());

        Classification switchRom = Classifier.classify("The Legend of Zelda Tears of the Kingdom [NSP]");
        assertEquals(Type.GAME, switchRom.type());
        assertEquals(Platform.SWITCH, switchRom.platform());
        assertEquals("Switch", switchRom.label());

        Classification tv = Classifier.classify("Breaking.Bad.S01E02.1080p.BluRay.x265");
        assertEquals(Type.VIDEO, tv.type());
        assertEquals("TV series", tv.label());

        Classification anime = Classifier.classify("[SubsPlease] Frieren - 01 (1080p) [1234ABCD].mkv");
        assertEquals(Type.VIDEO, anime.type());
        assertEquals("Anime", anime.label());

        Classification movie = Classifier.classify("The.Matrix.1999.2160p.UHD.BluRay.REMUX");
        assertEquals(Type.VIDEO, movie.type());
        assertEquals("Movie", movie.label());
        assertEquals(1999, movie.year());

        Classification discog = Classifier.classify("Pink Floyd - Complete Studio Discography (1967-2014) [FLAC]");
        assertEquals(Type.AUDIO, discog.type());
        assertEquals("Discography", discog.label());

        Classification audiobook = Classifier.classify("Dune by Frank Herbert Unabridged Audiobook.m4b");
        assertEquals(Type.AUDIO, audiobook.type());
        assertEquals("Audiobook", audiobook.label());

        Classification comic = Classifier.classify("Batman #001 (2024) (Digital).cbz");
        assertEquals(Type.BOOK, comic.type());
        assertEquals("Comic", comic.label());
        assertEquals(2024, comic.year());

        Classification manga = Classifier.classify("One Piece Vol 105 [Manga].cbz");
        assertEquals(Type.BOOK, manga.type());
        assertEquals("Manga", manga.label());

        Classification dataset = Classifier.classify("ImageNet 2012 Training Dataset");
        assertEquals(Type.DATA, dataset.type());
        assertEquals("Dataset", dataset.label());
    }

    @Test
    void gatesExternalArtworkLookupToMediaBooksAndGamesOnly() {
        Result movie = new Result("Dune", 10, 5, 1, "X", "magnet:?a", Type.VIDEO, "Movie", "Movie", 2021, -1, "", "");
        Result course = new Result("MIT 6.001", 10, 5, 1, "X", "magnet:?b", Type.VIDEO, "Course", "Course", 2020, -1, "", "");
        Result album = new Result("Rumours", 10, 5, 1, "X", "magnet:?c", Type.AUDIO, "Album", "Album", 1977, -1, "", "");
        Result game = new Result("Hades", 10, 5, 1, "X", "magnet:?d", Type.GAME, "PC Game", "Windows", 2020, -1, "", "");
        Result ebook = new Result("Dune", 10, 5, 1, "X", "magnet:?e", Type.BOOK, "eBook", "eBook", 1965, -1, "", "");
        Result paper = new Result("Attention Is All You Need", 10, 5, 1, "X", "magnet:?f", Type.BOOK, "Paper", "Paper", 2017, -1, "", "");
        Result os = new Result("Ubuntu 26.04", 10, 5, 1, "X", "magnet:?g", Type.SYSTEM, "Linux OS", "Linux", 2026, -1, "", "");
        Result data = new Result("Wikipedia Dump", 10, 5, 1, "X", "magnet:?h", Type.DATA, "Dataset", "Dataset", 2026, -1, "", "");

        assertTrue(Classifier.externalLookupEligible(movie));
        assertFalse(Classifier.externalLookupEligible(course));
        assertTrue(Classifier.externalLookupEligible(album));
        assertTrue(Classifier.externalLookupEligible(game));
        assertTrue(Classifier.externalLookupEligible(ebook));
        assertFalse(Classifier.externalLookupEligible(paper));
        assertFalse(Classifier.externalLookupEligible(os));
        assertFalse(Classifier.externalLookupEligible(data));
    }
}
