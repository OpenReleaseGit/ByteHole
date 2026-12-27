package app.bytehole.engine;

import app.bytehole.engine.TorrentView.FileView;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** What a file is, judged by its name: where to file it, whether it can be played, and whether it looks like a trap. */
public enum FileKind {
    VIDEO("Videos", "mkv mp4 avi mov m4v webm wmv mpg mpeg ts m2ts vob ogv flv"),
    MUSIC("Music", "mp3 flac m4a aac ogg opus wav wma alac ape m4b"),
    PICTURE("Pictures", "jpg jpeg png gif webp bmp tif tiff heic svg"),
    BOOK("Documents", "pdf epub mobi azw3 cbz cbr djvu txt doc docx odt rtf"),
    PROGRAM("Programs", "exe msi iso img dmg apk deb rpm appimage pkg msix"),
    ARCHIVE("Archives", "zip rar 7z tar gz xz zst bz2"),
    OTHER("Other", "");

    /** Names a video or music release carries and a program does not. */
    private static final Pattern MEDIA_NAME = Pattern.compile(
            "(?i)\\b(2160p|1080p|720p|480p|x26[45]|h\\.?26[45]|hevc|blu-?ray|b[dr]rip|web-?(dl|rip)|dvdrip|hdtv|hdcam|s\\d{2}e\\d{2}|flac|mp3|320kbps)\\b");
    /** Things Windows runs when double-clicked. */
    private static final Set<String> RUNS = Set.of("exe", "msi", "scr", "com", "bat", "cmd", "pif", "lnk", "vbs", "vbe", "js", "jse",
            "wsf", "hta", "ps1", "cpl", "jar", "reg", "msix", "appx", "url");

    public final String folder;
    private final Set<String> extensions;

    FileKind(String folder, String extensions) {
        this.folder = folder;
        this.extensions = Set.of(extensions.split(" "));
    }

    public static FileKind of(String name) {
        String extension = extension(name);
        for (FileKind kind : values()) if (!extension.isEmpty() && kind.extensions.contains(extension)) return kind;
        return OTHER;
    }

    /** Whether a media player opens it. A torrent only gets a Play button for video, see {@link #playFile}. */
    public boolean plays() { return this == VIDEO || this == MUSIC; }

    /**
     * The file a torrent's Play button opens: its largest video, and only when video is most of what is being
     * downloaded. A sample library or a game with a few clips in it is not something to watch. -1 when there is none.
     */
    public static int playFile(List<FileView> files) {
        boolean chosen = files.stream().anyMatch(FileView::wanted);
        long total = 0, video = 0;
        FileView largest = null;
        for (FileView f : files) {
            if (chosen && !f.wanted()) continue;
            total += f.size();
            if (of(f.name()) != VIDEO) continue;
            video += f.size();
            if (largest == null || f.size() > largest.size()) largest = f;
        }
        return largest != null && video > total / 2 ? largest.index() : -1;
    }

    /** The kind that makes up most of a torrent. */
    public static FileKind mostly(List<FileView> files) {
        Map<FileKind, Long> bytes = new HashMap<>();
        for (FileView f : files) if (f.wanted()) bytes.merge(of(f.name()), f.size(), Long::sum);
        return bytes.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(OTHER);
    }

    /** A warning in plain words, and the files it is about. */
    public record Warning(String text, Set<Integer> files) {}

    /** Looks for files that do not belong: a program inside a video release, a disguised extension, a password note. Null if clean. */
    public static Warning suspect(String torrentName, List<FileView> files) {
        long total = files.stream().mapToLong(FileView::size).sum();
        long media = files.stream().filter(f -> of(f.name()).plays()).mapToLong(FileView::size).sum();
        boolean claimsMedia = MEDIA_NAME.matcher(torrentName).find() || total > 0 && media > total / 2;
        Set<Integer> disguised = new HashSet<>(), programs = new HashSet<>(), notes = new HashSet<>();
        boolean archives = false;
        for (FileView f : files) {
            String name = f.name().substring(Math.max(f.name().lastIndexOf('/'), f.name().lastIndexOf('\\')) + 1).toLowerCase(Locale.ROOT);
            String extension = extension(name);
            archives |= of(name) == ARCHIVE;
            if (RUNS.contains(extension)) {
                String inner = extension(name.substring(0, name.length() - extension.length() - 1).strip());
                FileKind pretends = of("x." + inner);
                if (!inner.isEmpty() && pretends != OTHER && pretends != PROGRAM && pretends != ARCHIVE || name.contains("     ")) disguised.add(f.index());
                else if (claimsMedia && !extension.equals("url")) programs.add(f.index());
            }
            if (name.matches(".*\\b(password|passwort|codec|how to (open|play|unlock))\\b.*")) notes.add(f.index());
        }
        if (!disguised.isEmpty()) return new Warning("This looks fake. It contains a program dressed up as another kind of file.", disguised);
        if (!programs.isEmpty()) {
            return new Warning(media == 0 ? "This looks fake. It is named like a video or music, but what is inside is a program."
                    : "There is a program in with the video or music. It isn't needed to play anything and may be harmful.", programs);
        }
        if (!notes.isEmpty() && (claimsMedia || archives)) {
            return new Warning("It comes with a password or codec note. That is a common trick to send you to a harmful website.", notes);
        }
        return null;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).strip().toLowerCase(Locale.ROOT);
    }
}
