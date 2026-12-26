package app.bytehole.net;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;

/** Reads the RSS that torrent sites, Jackett and Prowlarr share, including the Torznab extras for seeds and size. */
public final class Rss {
    /** {@code link} is a magnet link or the address of a torrent file. Size, seeds and peers are -1 when the feed does not say. */
    public record Item(String title, String link, String id, long size, int seeds, int peers) {}

    private Rss() {}

    public static List<Item> parse(byte[] xml) throws IOException {
        Element root;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            // Feeds come from anywhere, so nothing in one may reach for files or other addresses.
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setXIncludeAware(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(null);
            root = builder.parse(new ByteArrayInputStream(xml)).getDocumentElement();
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("the answer is not a feed", e);
        }
        if (root.getLocalName().equals("error")) throw new IOException("it said: " + root.getAttribute("description"));
        List<Item> items = new ArrayList<>();
        for (String tag : new String[] {"item", "entry"}) {
            var found = root.getElementsByTagNameNS("*", tag);
            for (int i = 0; i < found.getLength(); i++) {
                Item item = item((Element) found.item(i));
                if (item != null) items.add(item);
            }
        }
        return items;
    }

    private static Item item(Element element) {
        String title = "", link = "", enclosure = "", magnet = "", id = "";
        long size = -1;
        int seeds = -1, peers = -1;
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element e)) continue;
            String text = e.getTextContent().strip(), name = e.getLocalName(), value = text;
            if (name.equals("attr")) {
                name = e.getAttribute("name");
                value = e.getAttribute("value");
            }
            switch (name) {
                case "title" -> title = value;
                case "link" -> link = value.isEmpty() ? e.getAttribute("href") : value;
                case "guid", "id" -> id = value;
                case "enclosure" -> {
                    enclosure = e.getAttribute("url");
                    if (size <= 0) size = number(e.getAttribute("length"));
                }
                case "magneturl", "magnetURI" -> magnet = value;
                case "size", "contentLength" -> size = Math.max(size, number(value));
                case "seeders", "seeds" -> seeds = (int) number(value);
                case "peers", "leechers" -> peers = (int) number(value);
                default -> { }
            }
        }
        for (String candidate : new String[] {link, enclosure, id}) if (magnet.isEmpty() && candidate.startsWith("magnet:")) magnet = candidate;
        String best = !magnet.isEmpty() ? magnet : !enclosure.isEmpty() ? enclosure : link;
        if (title.isEmpty() || best.isEmpty()) return null;
        return new Item(title, best, id.isEmpty() ? best : id, size, seeds, peers);
    }

    private static long number(String text) {
        try {
            return Long.parseLong(text.strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
