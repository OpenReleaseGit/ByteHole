package app.bytehole.net;

import app.bytehole.core.Log;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * A site that publishes its whole list as one feed. The list is fetched at most once a day, kept in the data folder,
 * and searched on this PC, so what people type is never sent to the site.
 */
final class Catalog {
    private static final Duration FRESH = Duration.ofDays(1);
    private static final Pattern YEAR = Pattern.compile("\\b(19|20)\\d\\d\\b");
    private static final int MAX_FOUND = 120;

    private record Row(Result result, String words) {}

    private final String name, address;
    private final Path file;
    private List<Row> rows = List.of();
    private long loaded;

    Catalog(String name, String address, Path file) {
        this.name = name;
        this.address = address;
        this.file = file;
    }

    List<Result> search(String query) throws IOException, InterruptedException {
        List<String> wanted = Ranking.words(query);
        List<Result> found = new ArrayList<>();
        for (Row row : rows()) if (wanted.stream().allMatch(row.words()::contains)) found.add(row.result());
        List<Result> best = Ranking.rank(query, found);
        return best.subList(0, Math.min(MAX_FOUND, best.size()));
    }

    private synchronized List<Row> rows() throws IOException, InterruptedException {
        long now = System.currentTimeMillis();
        if (!rows.isEmpty() && now - loaded < FRESH.toMillis()) return rows;
        boolean kept = Files.exists(file);
        if (!kept || now - Files.getLastModifiedTime(file).toMillis() > FRESH.toMillis()) {
            Path draft = file.resolveSibling(file.getFileName() + ".new.txt");
            try {
                Web.save(address, draft);
                rows = index(read(draft));
                if (rows.isEmpty()) throw new IOException("its list is empty");
                Files.move(draft, file, StandardCopyOption.REPLACE_EXISTING);
                loaded = now;
                return rows;
            } catch (IOException e) {
                if (!kept) throw e;
                Log.info("Keeping the older list of " + name + ": " + e);
            } finally {
                Files.deleteIfExists(draft);
            }
        }
        try {
            if (rows.isEmpty()) rows = index(read(file));
        } catch (IOException e) {
            Files.deleteIfExists(file);     // the next search fetches it again
            throw e;
        }
        loaded = now;
        return rows;
    }

    private static List<Row> index(List<Result> results) {
        return results.stream().map(r -> new Row(r, String.join(" ", Ranking.words(r.title() + " " + hints(r.type()))))).toList();
    }

    /** Words people use for a whole kind of thing, so that "linux iso" finds systems whose names lack them. */
    private static String hints(Type type) {
        return switch (type) {
            case SYSTEM -> "linux iso distro operating system";
            case SOFTWARE -> "software app program";
            case GAME -> "game games";
            case DATA -> "dataset data";
            default -> "";
        };
    }

    private List<Result> read(Path feed) throws IOException {
        try (InputStream in = Files.newInputStream(feed)) {
            return read(name, in);
        }
    }

    static List<Result> read(String source, InputStream in) throws IOException {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        List<Result> results = new ArrayList<>();
        try {
            XMLStreamReader xml = factory.createXMLStreamReader(in);
            Map<String, String> item = null;
            String field = null;
            while (xml.hasNext()) {
                switch (xml.next()) {
                    case XMLStreamConstants.START_ELEMENT -> {
                        field = xml.getLocalName();
                        if (field.equals("item")) item = new HashMap<>();
                    }
                    case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                        if (item != null && field != null && !field.equals("description")) item.merge(field, xml.getText(), String::concat);
                    }
                    case XMLStreamConstants.END_ELEMENT -> {
                        field = null;
                        if (item == null || !xml.getLocalName().equals("item")) break;
                        Result result = result(source, item);
                        if (result != null) results.add(result);
                        item = null;
                    }
                    default -> { }
                }
            }
        } catch (XMLStreamException e) {
            throw new IOException("its list could not be read", e);
        }
        return results;
    }

    private static Result result(String source, Map<String, String> item) {
        String title = text(item, "title"), link = text(item, "link"), hash = text(item, "infohash").toLowerCase();
        String category = text(item, "category");
        boolean academic = hash.matches("[0-9a-f]{40}");
        if (academic) {
            link = "magnet:?xt=urn:btih:" + hash + "&dn=" + Web.encode(title).replace("+", "%20") + "&tr=" + Web.encode("https://academictorrents.com/announce.php");
        } else {
            if (!link.startsWith("https://") || !link.endsWith(".torrent")) return null;
        }
        if (title.isEmpty()) return null;
        Matcher year = YEAR.matcher(text(item, "pubDate"));
        int parsedYear = year.find() ? Integer.parseInt(year.group()) : 0;
        List<String> cats = new ArrayList<>();
        if (!category.isEmpty()) cats.add(category);
        if (academic && cats.isEmpty()) cats.add("Dataset");
        Classifier.Classification c = Classifier.classify(new Classifier.Hints(
                title, List.of(), cats, link, academic ? "academictorrents" : "fosstorrents", parsedYear));
        Type type = c.type();
        String label = c.label(), sub = c.sub();
        if (!academic && type == Type.OTHER) {
            type = Type.SOFTWARE;
            if (label.isEmpty()) label = "App";
            if (sub.isEmpty()) sub = "App";
        } else if (academic && type == Type.OTHER) {
            type = Type.DATA;
            if (label.isEmpty()) label = "Dataset";
            if (sub.isEmpty()) sub = "Dataset";
        }
        return new Result(title, Search.number(text(item, "size")), -1, -1, source, link,
                type, label, sub, c.year(), -1, "", "");
    }

    private static String text(Map<String, String> item, String name) { return item.getOrDefault(name, "").strip(); }
}
