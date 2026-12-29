package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.net.Search.Result;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.Elements;

/**
 * Fetches and extracts structured, XSS-safe forum/source post details when a user expands a search result card.
 * Authenticated provider pages (such as RuTracker topics) are fetched through the provider's own session cookies;
 * Internet Archive pages use its fast JSON metadata endpoint; other public HTTP(S) pages fall back to a safe
 * public fetch with private-network SSRF protection.
 */
public final class PostDetails {
    @FunctionalInterface
    public interface PageFetcher {
        String fetch(Result result, URI uri) throws IOException, InterruptedException;
    }

    public record Spoiler(String title, String body) {}
    /** {@code original} is the name as posted when {@code name} is a translation of it, and empty otherwise. */
    public record FileEntry(String name, long size, String original) {
        public FileEntry(String name, long size) { this(name, size, ""); }
    }

    public record Details(
            String author,
            String posted,
            String categoryPath,
            List<String[]> fields,
            String summary,
            List<Spoiler> spoilers,
            List<FileEntry> files,
            String sourceUrl,
            String note,
            List<String> images,
            boolean untranslated
    ) {
        public Details(String author, String posted, String categoryPath, List<String[]> fields, String summary, List<Spoiler> spoilers,
                       List<FileEntry> files, String sourceUrl, String note) {
            this(author, posted, categoryPath, fields, summary, spoilers, files, sourceUrl, note, List.of(), false);
        }

        Details with(List<String> pictures) {
            return new Details(author, posted, categoryPath, fields, summary, spoilers, files, sourceUrl, note, List.copyOf(pictures), untranslated);
        }

        public static Details empty(String sourceUrl, String note) {
            return new Details("", "", "", List.of(), "", List.of(), List.of(), sourceUrl == null ? "" : sourceUrl, note == null ? "" : note);
        }

        public String toJson() {
            Json j = new Json().object()
                    .put("author", author)
                    .put("posted", posted)
                    .put("categoryPath", categoryPath)
                    .put("summary", summary)
                    .put("sourceUrl", sourceUrl)
                    .put("note", note)
                    .put("untranslated", untranslated)
                    .put("images", images.size());     // the page asks for them by number, never by address
            j.key("fields").array();
            for (String[] f : fields) {
                if (f.length >= 2) j.object().put("k", f[0]).put("v", f[1]).endObject();
            }
            j.endArray().key("spoilers").array();
            for (Spoiler s : spoilers) {
                j.object().put("title", s.title()).put("body", s.body()).endObject();
            }
            j.endArray().key("files").array();
            for (FileEntry f : files) {
                j.object().put("name", f.name()).put("size", f.size()).put("original", f.original()).endObject();
            }
            return j.endArray().endObject().toString();
        }
    }

    private static final int MAX_CACHE = 64;
    private static final long CACHE_TTL_MS = 15 * 60_000L;
    private static final int MAX_SUMMARY_CHARS = 12_000;
    private static final int MAX_SPOILER_CHARS = 8_000;
    private static final int MAX_SPOILERS = 12;
    private static final int MAX_FIELDS = 16;
    private static final int MAX_FILES = 40;
    private static final int MAX_IMAGES = 12;
    private static final Pattern ARCHIVE_DETAILS = Pattern.compile("^/details/([^/?#]+)");
    private static final Pattern FIELD_LINE = Pattern.compile("^([^:\\n]{2,42}):\\s*(.+)$");

    private record Cached(Details details, long at) {}

    private final PageFetcher providerFetcher;
    private final Map<String, Cached> cache = new LinkedHashMap<>(MAX_CACHE, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) { return size() > MAX_CACHE; }
    };

    public PostDetails(PageFetcher providerFetcher) {
        this.providerFetcher = providerFetcher == null ? (r, u) -> null : providerFetcher;
    }

    public Details get(Result result) throws InterruptedException {
        if (result == null) return Details.empty("", "Result is no longer available.");
        String pageUrl = result.page().strip();
        if (pageUrl.isEmpty()) {
            return Details.empty("", "This source does not publish a separate post page for this result.");
        }
        String cacheKey = result.source() + "|" + pageUrl;
        synchronized (cache) {
            Cached hit = cache.get(cacheKey);
            if (hit != null && System.currentTimeMillis() - hit.at() < CACHE_TTL_MS) return hit.details();
        }

        Details loaded = fetchAndParse(result, pageUrl);
        synchronized (cache) {
            cache.put(cacheKey, new Cached(loaded, System.currentTimeMillis()));
        }
        return loaded;
    }

    private Details fetchAndParse(Result result, String pageUrl) throws InterruptedException {
        URI uri;
        try {
            uri = new URI(pageUrl);
        } catch (URISyntaxException e) {
            return Details.empty(pageUrl, "The post address could not be read.");
        }
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            return Details.empty("", "Unsupported post address.");
        }

        // Fast structured path for Internet Archive item pages
        if (uri.getHost() != null && uri.getHost().toLowerCase(Locale.ROOT).endsWith("archive.org")) {
            Matcher m = ARCHIVE_DETAILS.matcher(uri.getPath() == null ? "" : uri.getPath());
            if (m.find()) {
                try {
                    String json = Web.get("https://archive.org/metadata/" + Web.encode(m.group(1))).text();
                    Details parsed = parseArchiveMetadata(json, pageUrl);
                    if (!parsed.summary().isEmpty() || !parsed.fields().isEmpty() || !parsed.files().isEmpty()) {
                        return parsed;
                    }
                } catch (IOException e) {
                    Log.info("Archive metadata fetch failed for " + pageUrl + ": " + e.getMessage());
                }
            }
        }

        String html = null;
        try {
            html = providerFetcher.fetch(result, uri);
        } catch (IOException e) {
            Log.info("Authenticated post fetch failed for " + pageUrl + ": " + e.getMessage());
            return Details.empty(pageUrl, "Could not load the forum post: " + e.getMessage() + ".");
        }

        if (html == null) {
            if (!isPublicHost(uri.getHost())) {
                return Details.empty(pageUrl, "Open this post in your browser to view its full details.");
            }
            try {
                html = Web.get(pageUrl).text();
            } catch (IOException e) {
                Log.info("Public post fetch failed for " + pageUrl + ": " + e.getMessage());
                return Details.empty(pageUrl, "Could not load the post page right now. You can open it directly in your browser.");
            }
        }

        return parseHtml(html, pageUrl);
    }

    /** Parses a RuTracker forum topic page or generic tracker/web page into clean structured post details. */
    public static Details parseHtml(String html, String pageUrl) {
        if (html == null || html.isBlank()) {
            return Details.empty(pageUrl, "The post page returned no readable content.");
        }
        Document doc = Jsoup.parse(html, pageUrl == null ? "" : pageUrl);
        doc.select("script, style, noscript, iframe, object, embed, form").remove();

        // RuTracker / phpBB forum topic layout
        Element rtBody = doc.selectFirst("div.post_body");
        if (rtBody != null) {
            return parseRuTracker(doc, rtBody, pageUrl);
        }

        // Generic torrent/forum description containers
        String author = textOf(doc.selectFirst("[rel=author], .author, .uploader, .username, .nick"));
        String posted = textOf(doc.selectFirst("time, .post-date, .date, .uploaded"));
        String breadcrumb = joinTexts(doc.select(".breadcrumb a, nav[aria-label*=breadcrumb] a, .nav a"), " › ", 5);

        Element container = doc.selectFirst(
                ".model-card-content, .torrent-description, #torrent-description, #description, .description, #descript, " +
                ".post-content, .entry-content, article, main");
        String bodyText = container != null ? cleanBlockText(container, MAX_SUMMARY_CHARS) : "";
        if (bodyText.length() < 30) {
            String metaDesc = attrOf(doc.selectFirst("meta[name=description], meta[property=og:description]"), "content");
            if (metaDesc.length() > bodyText.length()) bodyText = metaDesc;
        }
        if (container == null && bodyText.length() < 80) {
            // Old sites mark nothing up. The element with the most words of its own is then the description.
            Element longest = null;
            for (Element el : doc.select("p, td, div, font, span")) if (longest == null || el.ownText().length() > longest.ownText().length()) longest = el;
            if (longest != null && longest.ownText().length() > Math.max(60, bodyText.length())) bodyText = cleanBlockText(longest, MAX_SUMMARY_CHARS);
        }
        List<String[]> fields = new ArrayList<>();
        String summary = splitFieldsFromText(bodyText, fields);
        List<String> images = images(container != null ? container : doc, container == null);
        String cover = absolute(doc.selectFirst("meta[property=og:image]"), "content");
        if (!cover.isEmpty() && images.isEmpty() && !NOT_A_PICTURE.matcher(cover).find()) images.add(cover);
        if (summary.isEmpty() && fields.isEmpty()) {
            return Details.empty(pageUrl, "No post description was found on this page. Use Open original post to view it in your browser.").with(images);
        }
        return new Details(author, posted, breadcrumb, fields, trimTo(summary, MAX_SUMMARY_CHARS), List.of(), List.of(), pageUrl, "").with(images);
    }

    private static Details parseRuTracker(Document doc, Element postBody, String pageUrl) {
        Element postRow = postBody.closest("tbody, tr, .post_wrap");
        String author = textOf(postRow != null ? postRow.selectFirst("p.nick a, p.nick, .poster_info .nick") : doc.selectFirst("p.nick a, p.nick"));
        String posted = textOf(postRow != null ? postRow.selectFirst("a.p-link.small, .p-link") : doc.selectFirst("a.p-link.small"));
        String breadcrumb = joinTexts(doc.select("td.nav.w100 a, td.nav a.nav"), " › ", 6);

        List<String> images = images(postBody, false);
        Element clone = postBody.clone();
        clone.select(".signature, .post-br-clear, .post-align img.postImg, img.smile").remove();

        // Pull out RuTracker collapsible spoilers (.sp-wrap) as native interactive sections
        List<Spoiler> spoilers = new ArrayList<>();
        for (Element sp : clone.select("div.sp-wrap")) {
            if (spoilers.size() >= MAX_SPOILERS) {
                sp.remove();
                continue;
            }
            String spTitle = textOf(sp.selectFirst(".sp-head"));
            Element spBodyEl = sp.selectFirst(".sp-body");
            String spBody = spBodyEl != null ? cleanBlockText(spBodyEl, MAX_SPOILER_CHARS) : "";
            if (!spBody.isBlank()) {
                spoilers.add(new Spoiler(spTitle.isBlank() ? "Details" : spTitle, spBody));
            }
            sp.remove();
        }

        String rawText = cleanBlockText(clone, MAX_SUMMARY_CHARS + 2000);
        List<String[]> fields = new ArrayList<>();
        String summary = splitFieldsFromText(rawText, fields);

        return new Details(author, posted, breadcrumb, fields, trimTo(summary, MAX_SUMMARY_CHARS), spoilers, List.of(), pageUrl, "").with(images);
    }

    /** Parses Internet Archive's /metadata/<id> JSON payload into structured post details + file list. */
    public static Details parseArchiveMetadata(String json, String pageUrl) {
        if (json == null || json.isBlank()) return Details.empty(pageUrl, "");
        Object parsed;
        try {
            parsed = Json.parse(json);
        } catch (IllegalArgumentException e) {
            return Details.empty(pageUrl, "");
        }
        if (!(parsed instanceof Map<?, ?> root)) return Details.empty(pageUrl, "");
        Map<?, ?> meta = root.get("metadata") instanceof Map<?, ?> m ? m : Map.of();

        String author = stringValue(meta.get("creator"));
        String posted = stringValue(meta.get("date"));
        if (posted.isEmpty()) posted = stringValue(meta.get("publicdate"));
        String collections = stringValue(meta.get("collection"));
        String subject = stringValue(meta.get("subject"));

        List<String[]> fields = new ArrayList<>();
        addField(fields, "Media type", stringValue(meta.get("mediatype")));
        addField(fields, "Language", stringValue(meta.get("language")));
        addField(fields, "Publisher", stringValue(meta.get("publisher")));
        addField(fields, "Subjects", subject);
        addField(fields, "License", stringValue(meta.get("licenseurl")));

        String descHtml = stringValue(meta.get("description"));
        String summary = descHtml.isEmpty() ? "" : cleanBlockText(Jsoup.parseBodyFragment(descHtml).body(), MAX_SUMMARY_CHARS);

        List<FileEntry> files = new ArrayList<>();
        if (root.get("files") instanceof List<?> list) {
            for (Object each : list) {
                if (files.size() >= MAX_FILES) break;
                if (!(each instanceof Map<?, ?> fm)) continue;
                String name = stringValue(fm.get("name"));
                if (name.isEmpty() || name.endsWith("_meta.xml") || name.endsWith("_files.xml") || name.endsWith("_meta.sqlite") || name.endsWith(".torrent") || name.endsWith("_thumb.jpg")) {
                    continue;
                }
                long sz = Search.number(fm.get("size"));
                files.add(new FileEntry(name, sz));
            }
        }
        return new Details(author, posted, collections.replace(",", " › "), fields, trimTo(summary, MAX_SUMMARY_CHARS), List.of(), files, pageUrl, "").with(archiveImages(root, stringValue(meta.get("identifier"))));
    }

    /** An Archive item's own pictures. Its cover comes first, and the many small copies the Archive makes are left out. */
    private static List<String> archiveImages(Map<?, ?> root, String id) {
        List<String> images = new ArrayList<>();
        if (!id.matches("[\\w.-]+") || !(root.get("files") instanceof List<?> list)) return images;
        String base = "https://archive.org/download/" + id + "/";
        for (Object each : list) {
            if (images.size() >= MAX_IMAGES) break;
            if (!(each instanceof Map<?, ?> file)) continue;
            String name = stringValue(file.get("name")), lower = name.toLowerCase(Locale.ROOT);
            boolean cover = lower.equals("__ia_thumb.jpg");
            if (!lower.matches(".*\\.(jpe?g|png|gif|webp)") || !cover && (lower.contains("_thumb") || !"original".equals(stringValue(file.get("source"))))) continue;
            if (Search.number(file.get("size")) > Thumbs.MAX_BYTES) continue;
            String address = base + Web.encode(name).replace("+", "%20").replace("%2F", "/");
            if (cover) images.addFirst(address);
            else images.add(address);
        }
        return images.size() > 1 && images.getFirst().endsWith("__ia_thumb.jpg") ? images.subList(1, images.size()) : images;
    }

    /**
     * The pictures in a post, in reading order. Forums often leave the address in an attribute that a script turns into a
     * picture. With {@code picky}, for pages where the post could not be told from the rest, only pictures that say what they are count.
     */
    private static List<String> images(Element post, boolean picky) {
        List<String> images = new ArrayList<>();
        for (Element el : post.select("img, var[title^=http]")) {
            if (images.size() >= MAX_IMAGES) break;
            String address = "";
            for (String attribute : el.normalName().equals("img") ? new String[] {"data-src", "data-original", "data-lazy-src", "src"} : new String[] {"title"}) {
                if (address.isEmpty()) address = absolute(el, attribute);
            }
            if (address.isEmpty() || images.contains(address) || NOT_A_PICTURE.matcher(address).find()) continue;
            if (small(el, "width") || small(el, "height") || picky && !PICTURE.matcher(address).find()) continue;
            images.add(address);
        }
        return images;
    }

    private static final Pattern NOT_A_PICTURE = Pattern.compile("(?i)smil(e|ies)|emoji|/icons?/|favicon|avatar|spacer|pixel\\.|/ranks?/|/flags?/|badge|shields\\.io|\\.svg(\\?|$)");
    private static final Pattern PICTURE = Pattern.compile("(?i)grab|poster|cover|screen|preview|torrent-images");

    private static boolean small(Element el, String side) {
        String value = el.attr(side).replaceAll("px$", "");
        return value.matches("\\d{1,4}") && Integer.parseInt(value) < 48;
    }

    private static String absolute(Element el, String attribute) {
        String address = el == null || el.attr(attribute).startsWith("data:") ? "" : el.absUrl(attribute);
        return address.startsWith("http://") || address.startsWith("https://") ? address : "";
    }

    private static void addField(List<String[]> fields, String key, String value) {
        if (fields.size() >= MAX_FIELDS || value == null || value.isBlank()) return;
        String clean = value.strip();
        if (clean.length() > 260) clean = clean.substring(0, 257) + "…";
        fields.add(new String[] { key, clean });
    }

    /** Separates leading forum "Key: Value" header lines from narrative body paragraphs. */
    private static String splitFieldsFromText(String text, List<String[]> fields) {
        if (text == null || text.isBlank()) return "";
        StringBuilder body = new StringBuilder();
        String[] lines = text.split("\\r?\\n");
        boolean inHeader = true;
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty()) {
                if (body.length() > 0 && !body.toString().endsWith("\n\n")) body.append("\n\n");
                continue;
            }
            if (inHeader && fields.size() < MAX_FIELDS) {
                Matcher m = FIELD_LINE.matcher(line);
                if (m.matches()) {
                    String k = m.group(1).strip();
                    String v = m.group(2).strip();
                    // Stop treating lines as header specs once we hit "Description" / "Описание"
                    String kLow = k.toLowerCase(Locale.ROOT);
                    if (kLow.equals("описание") || kLow.equals("description") || kLow.equals("доп. информация") || kLow.equals("about")) {
                        inHeader = false;
                        if (!v.isEmpty()) body.append(v).append('\n');
                        continue;
                    }
                    if (!v.isEmpty() && v.length() <= 240 && !kLow.startsWith("http")) {
                        fields.add(new String[] { k, v });
                        continue;
                    }
                } else if (!fields.isEmpty() && line.length() > 80) {
                    inHeader = false;
                }
            }
            body.append(line).append('\n');
        }
        return body.toString().replaceAll("\\n{3,}", "\n\n").strip();
    }

    /** Converts a DOM element to readable plain text while preserving paragraph, break, and list structure. */
    static String cleanBlockText(Element root, int maxChars) {
        StringBuilder out = new StringBuilder();
        appendNodes(root, out, maxChars + 500);
        String text = out.toString()
                .replace('\u00A0', ' ')
                .replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n[ \\t]+", "\n")
                .replaceAll("[ \\t]{2,}", " ")
                .replaceAll("\\n{3,}", "\n\n")
                .strip();
        return trimTo(text, maxChars);
    }

    private static void appendNodes(Node node, StringBuilder out, int limit) {
        if (out.length() >= limit) return;
        if (node instanceof TextNode tn) {
            out.append(tn.text());
            return;
        }
        if (!(node instanceof Element el)) return;
        String tag = el.normalName();
        if (tag.equals("br")) {
            out.append('\n');
            return;
        }
        if (tag.equals("hr")) {
            out.append("\n\n");
            return;
        }
        boolean block = tag.equals("p") || tag.equals("div") || tag.equals("li") || tag.equals("tr")
                || tag.equals("h1") || tag.equals("h2") || tag.equals("h3") || tag.equals("h4")
                || tag.equals("blockquote") || tag.equals("pre");
        if (block && out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
        if (tag.equals("li")) out.append("• ");
        for (Node child : el.childNodes()) {
            appendNodes(child, out, limit);
            if (out.length() >= limit) return;
        }
        if (block && out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
    }

    private static String trimTo(String text, int max) {
        if (text == null || text.length() <= max) return text == null ? "" : text;
        return text.substring(0, max).stripTrailing() + "\n…";
    }

    private static String textOf(Element el) { return el == null ? "" : el.text().strip(); }

    private static String attrOf(Element el, String attr) { return el == null ? "" : el.attr(attr).strip(); }

    private static String joinTexts(Elements els, String sep, int limit) {
        List<String> parts = new ArrayList<>();
        for (Element el : els) {
            if (parts.size() >= limit) break;
            String t = el.text().strip();
            if (!t.isEmpty() && !parts.contains(t)) parts.add(t);
        }
        return String.join(sep, parts);
    }

    private static String stringValue(Object value) {
        if (value == null) return "";
        if (value instanceof List<?> list) {
            List<String> parts = new ArrayList<>();
            for (Object item : list) {
                String s = item == null ? "" : item.toString().strip();
                if (!s.isEmpty() && !parts.contains(s)) parts.add(s);
            }
            return String.join(", ", parts);
        }
        return value.toString().strip();
    }

    static boolean isPublicHost(String host) {
        if (host == null || host.isBlank()) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        if (lower.equals("localhost") || lower.endsWith(".local") || lower.endsWith(".internal")) return false;
        try {
            for (InetAddress addr : InetAddress.getAllByName(host)) {
                if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
                    return false;
                }
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
