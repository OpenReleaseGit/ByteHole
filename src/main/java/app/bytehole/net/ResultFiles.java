package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.net.Search.Result;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.TorrentInfo;

/**
 * The files inside a search result, read before anything is downloaded: from the torrent file the site gives out, or,
 * for a magnet link, from the peers that already have it.
 */
public final class ResultFiles {
    private static final int MOST = 2000, REMEMBERED = 200, PATIENCE_SECONDS = 25;

    public record Entry(String name, long size) {}

    /** {@code more} counts the files left out of a very long list. {@code note} says why there is no list, or is empty. */
    public record Listing(List<Entry> files, int more, long total, String note) {
        static Listing none(String note) { return new Listing(List.of(), 0, 0, note); }

        public String toJson() {
            Json j = new Json().object().put("total", total).put("more", more).put("note", note).key("files").array();
            for (Entry e : files) j.object().put("name", e.name()).put("size", e.size()).endObject();
            return j.endArray().endObject().toString();
        }
    }

    public interface Fetcher {
        Web.Reply fetch(Result result) throws IOException, InterruptedException;
    }

    /** Asks peers for the description of a magnet link and downloads nothing else. Null when nobody answered in time. */
    public interface Peek {
        byte[] metadata(String magnet, int seconds);
    }

    private final Fetcher fetcher;
    private volatile Peek peek = (magnet, seconds) -> null;
    private final Map<String, Listing> seen = Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Listing> eldest) { return size() > REMEMBERED; }
    });

    public ResultFiles(Fetcher fetcher) { this.fetcher = fetcher; }

    public void peek(Peek peek) { this.peek = peek; }

    public Listing get(Result result) throws InterruptedException {
        Listing known = seen.get(result.link());
        if (known != null) return known;
        Listing listing;
        try {
            Web.Reply reply = fetcher.fetch(result);
            if (reply.magnet() != null) {
                byte[] described = peek.metadata(reply.magnet(), PATIENCE_SECONDS);
                if (described == null) return Listing.none("Nobody who has this torrent answered, so its files are not known yet. Try again in a moment.");
                listing = read(described);
            } else {
                listing = read(reply.body());
            }
        } catch (IOException | RuntimeException e) {
            return Listing.none("The file list could not be read: " + (e.getMessage() == null ? "the site did not answer" : e.getMessage()) + ".");
        }
        if (listing.note().isEmpty()) seen.put(result.link(), listing);
        return listing;
    }

    /** The files a torrent file describes, largest folders first as the torrent lists them, without padding files. */
    public static Listing read(byte[] torrent) {
        TorrentInfo info;
        try {
            info = TorrentInfo.bdecode(torrent);
        } catch (RuntimeException e) {
            return Listing.none("The site gave something that is not a torrent file.");
        }
        FileStorage storage = info.files();
        List<Entry> files = new ArrayList<>();
        int more = 0;
        for (int i = 0; i < storage.numFiles(); i++) {
            String path = storage.filePath(i).replace('\\', '/');
            if (path.contains("/.pad/") || path.startsWith(".pad/") || path.contains("_____padding_file_")) continue;
            if (files.size() < MOST) files.add(new Entry(path, storage.fileSize(i)));
            else more++;
        }
        return new Listing(List.copyOf(files), more, storage.totalSize(), "");
    }
}
