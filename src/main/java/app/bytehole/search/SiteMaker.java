package app.bytehole.search;

import app.bytehole.net.Search.Result;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.snakeyaml.engine.v2.api.Dump;
import org.snakeyaml.engine.v2.api.DumpSettings;
import org.snakeyaml.engine.v2.common.FlowStyle;

/**
 * Writes a site file from nothing but the site's address: finds its search, looks for the part of the answer that
 * repeats around each torrent, and keeps the result only when a real search and a real torrent come out of it.
 */
final class SiteMaker {
    /** {@code word} is what the last test looked for. A {@code list} has no search of its own, so its whole page is read each time. */
    record Made(String yaml, String name, int found, String word, boolean list) {}

    /** One way of asking the site. The address and inputs hold {@link #WORDS} where the search goes. */
    private record Ask(String address, boolean post, Map<String, String> inputs) {}

    /** Where the results are on a page and how to read them. */
    private record Shape(Map<String, Object> rows, Map<String, Object> fields, Map<String, Object> download, List<String> titles) {}

    private static final String WORDS = "{{ .Keywords }}", NONSENSE = "zqxvkwyj";
    private static final int MAX_REQUESTS = 30;
    private static final Duration LONGEST = Duration.ofSeconds(90);
    private static final double MOST = 0.75; // of the rows a rule has to fit
    private static final String MAGNET = "a[href^=\"magnet:\"]";
    private static final List<String> TORRENTS = List.of(MAGNET, "a[href$=\".torrent\"]", "a[href*=\".torrent\"]", "a[href*=\"download\"]");
    private static final Pattern QUERY_NAME = Pattern.compile("q|s|query|search|keywords?|nm|term|terms|text|find|(search|q|s)[_-]?(query|text|term|str|string|word|words|for)|.*(search|keyword).*", Pattern.CASE_INSENSITIVE);
    private static final Pattern BROWSE = Pattern.compile("\\b(search|browse|torrents?|downloads?|releases|files)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DULL = Pattern.compile("(?i)\\W*(direct |get |the )*(download|magnet|torrent|link|get)?( file| link| torrent)?s?\\W*");
    private static final String SIZE = "(?i)(\\d[\\d.,]*\\s*(?:[KMGT]i?B|bytes))\\b", NUMBER = "\\d[\\d,. ]*";
    private static final String SEEDS = "(?i)\\bseed(?:er)?s?\\b\\W{0,3}(\\d[\\d,]*)", LEECHES = "(?i)\\bleech(?:er)?s?\\b\\W{0,3}(\\d[\\d,]*)";

    private final Vault vault;
    private final Limits limits;
    private final Browser browser;
    private final long deadline = System.nanoTime() + LONGEST.toNanos();
    private int requests;
    private URI root;
    private Charset charset = StandardCharsets.UTF_8;
    private String name, lastProblem;

    SiteMaker(Vault vault, Limits limits) {
        this.vault = vault;
        this.limits = limits;
        browser = new Browser(limits, 0);
    }

    /** Every exception's message completes "That site could not be added: ". */
    Made make(String address) throws IOException, InterruptedException {
        URI start = address(address);
        Document home;
        try {
            home = open(start, null);
        } catch (java.net.ConnectException | java.net.http.HttpTimeoutException | javax.net.ssl.SSLException e) {
            if (address.contains("://")) throw e;
            home = open(start = URI.create(start.toString().replaceFirst("https", "http")), null);
        }
        URI at = URI.create(home.location());
        if (!at.getHost().equals(start.getHost())) start = at;
        root = at.resolve("/");
        charset = home.charset();
        name = name(home);

        Set<Ask> asks = new LinkedHashSet<>();
        Set<String> words = new LinkedHashSet<>();
        pasted(start, asks, words);
        List<Document> pages = new ArrayList<>(List.of(home));
        openSearch(home, asks);
        forms(home, asks);
        if (asks.isEmpty()) {
            for (String next : browsePages(home)) {
                try {
                    Document page = open(URI.create(next), null);
                    pages.add(page);
                    forms(page, asks);
                } catch (IOException e) {
                    lastProblem = Providers.reason(e);
                }
            }
        }
        boolean guessed = asks.isEmpty();
        if (guessed) for (String guess : List.of("?s=", "search?q=")) asks.add(new Ask(root + guess + WORDS, false, Map.of()));

        // Something the site is known to have is the best thing to look for.
        for (Document page : pages) {
            Shape shape = direct(page);
            if (shape != null) shape.titles().stream().limit(3).map(SiteMaker::keyWord).filter(Objects::nonNull).forEach(words::add);
        }
        words.addAll(List.of("linux", "ubuntu", "open"));

        for (Ask ask : asks) {
            for (String word : words) {
                if (spent()) break;
                try {
                    Made made = attempt(ask, word);
                    if (made != null) return made;
                } catch (IOException e) {
                    lastProblem = Providers.reason(e);
                    break; // this way of asking is no good, whatever the word
                }
            }
        }
        for (Document page : pages) {
            Shape shape = direct(page);
            String word = shape == null ? null : shape.titles().stream().map(SiteMaker::keyWord).filter(Objects::nonNull).findFirst().orElse(null);
            if (word == null) continue;
            try {
                Made made = prove(new Ask(page.location(), false, Map.of()), shape, word, true);
                if (made != null) return made;
            } catch (IOException e) {
                lastProblem = Providers.reason(e);
            }
        }
        if (pages.stream().anyMatch(p -> p.selectFirst("input[type=password]") != null)) throw new IOException("it seems to want a sign-in first, which ByteHole can't set up by itself");
        if (!guessed) throw new IOException("it has a search, but ByteHole found no torrents it could use in the results" + (lastProblem == null ? "" : " (" + lastProblem + ")"));
        throw new IOException("ByteHole found no search box or list of torrents on that page. If the site has a search, search for something there and paste the address of the results");
    }

    private boolean spent() { return requests >= MAX_REQUESTS || System.nanoTime() > deadline; }

    private static URI address(String given) throws IOException {
        String text = given.strip().replace(" ", "%20");
        if (!text.contains("://")) text = "https://" + text;
        try {
            URI uri = URI.create(text);
            if (uri.getHost() != null && List.of("http", "https").contains(uri.getScheme().toLowerCase(Locale.ROOT)) && uri.getUserInfo() == null) {
                return URI.create(uri.getScheme().toLowerCase(Locale.ROOT) + "://" + uri.getRawAuthority() + (uri.getRawPath().isEmpty() ? "/" : uri.getRawPath()) + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()));
            }
        } catch (IllegalArgumentException e) {
            // Said below.
        }
        throw new IOException("that is not a web address. It should look like example.org");
    }

    private Document open(URI address, String form) throws IOException, InterruptedException {
        if (spent()) throw new IOException("it is taking too long to work out");
        requests++;
        Browser.Page page = form == null ? browser.read(address, Map.of()) : browser.send(address, form, Map.of());
        if (page.body() == null) return new Document(page.at().toString());
        Document document = Jsoup.parse(new ByteArrayInputStream(page.body()), null, page.at().toString());
        if (page.status() == 401 || page.status() == 403) throw new IOException(document.title().toLowerCase(Locale.ROOT).contains("just a moment")
                ? "it checks that visitors use a web browser, so ByteHole can't search it" : "it turned ByteHole away with error " + page.status());
        if (page.status() != 200) throw new IOException("it answered with error " + page.status());
        return document;
    }

    private static String name(Document home) {
        String host = URI.create(home.location()).getHost().replaceFirst("^www\\.", ""), label = host.split("\\.")[0].replaceAll("[^a-z0-9]", "");
        Element said = home.selectFirst("meta[property=og:site_name]");
        List<String> names = new ArrayList<>(said == null ? List.of() : List.of(said.attr("content")));
        // Of a title such as "Free films | Example", the part that is like the address is the name.
        for (String part : home.title().split("\\s[|–—:·-]\\s|\\s*[|»]\\s*")) if (label.length() > 2 && part.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "").contains(label)) names.add(part);
        return names.stream().map(String::strip).filter(n -> n.length() > 1 && n.length() <= 40).findFirst().orElse(host);
    }

    // ---- Finding the search ----

    /** An address copied from a results page shows where the words go. */
    private static void pasted(URI start, Set<Ask> asks, Set<String> words) {
        if (start.getRawQuery() != null) {
            Map<String, String> inputs = new LinkedHashMap<>();
            boolean known = false;
            for (String pair : start.getRawQuery().split("&")) {
                String[] parts = pair.split("=", 2);
                String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8), value = parts.length < 2 ? "" : URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                if (!known && !value.isBlank() && QUERY_NAME.matcher(key).matches()) {
                    known = true;
                    words.add(value.strip());
                    value = WORDS;
                } else if (value.contains("{{")) continue;
                inputs.put(key, value);
            }
            if (known) asks.add(new Ask(start.toString().split("\\?")[0], false, inputs));
        }
        Matcher path = Pattern.compile("^(.*/search/)([^/?]+)(.*)$").matcher(start.toString());
        if (path.matches()) {
            words.add(URLDecoder.decode(path.group(2), StandardCharsets.UTF_8));
            asks.add(new Ask(path.group(1) + WORDS + path.group(3), false, Map.of()));
        }
    }

    /** Sites can publish how browsers should search them. */
    private void openSearch(Document home, Set<Ask> asks) throws InterruptedException {
        Element link = home.selectFirst("link[rel=search][type=application/opensearchdescription+xml][href]");
        if (link == null || !ours(link.absUrl("href"))) return;
        try {
            for (Element url : open(URI.create(link.absUrl("href")), null).select("url[template]")) {
                String template = url.attr("template");
                if (!url.attr("type").contains("html") || url.attr("method").equalsIgnoreCase("post") || !template.contains("{searchTerms}")) continue;
                template = template.replaceAll("[?&][^?&=]+=\\{[^}]*\\?}", "").replace("{searchTerms}", WORDS);
                if (ours(template.replace(WORDS, "x"))) asks.add(new Ask(template, false, Map.of()));
            }
        } catch (IOException | IllegalArgumentException e) {
            lastProblem = null; // the page's own form will do
        }
    }

    private void forms(Document page, Set<Ask> asks) {
        List<Ask> likely = new ArrayList<>(), others = new ArrayList<>();
        for (Element form : page.select("form")) {
            if (form.selectFirst("input[type=password]") != null) continue;
            Element box = null;
            for (Element input : form.select("input[name]")) {
                String type = input.attr("type").toLowerCase(Locale.ROOT);
                if (type.equals("search") || List.of("", "text").contains(type) && QUERY_NAME.matcher(input.attr("name")).matches()) { box = input; break; }
            }
            String action = form.hasAttr("action") && !form.attr("action").isBlank() ? form.absUrl("action") : page.location();
            if (box == null || !ours(action)) continue;
            Map<String, String> inputs = new LinkedHashMap<>();
            for (Element input : form.select("input[name], select[name]")) {
                String type = input.attr("type").toLowerCase(Locale.ROOT), value = input.val();
                if (input.tagName().equals("select")) {
                    Element option = input.selectFirst("option[selected]") != null ? input.selectFirst("option[selected]") : input.selectFirst("option");
                    value = option == null ? "" : option.hasAttr("value") ? option.attr("value") : option.text();
                } else if (List.of("submit", "button", "image", "reset", "file").contains(type) || List.of("checkbox", "radio").contains(type) && !input.hasAttr("checked")) continue;
                if (input == box) value = WORDS;
                else if (value.contains("{{") || value.isEmpty()) continue;
                inputs.put(input.attr("name"), value);
            }
            boolean post = form.attr("method").equalsIgnoreCase("post");
            Ask ask = new Ask(post ? action.split("#")[0] : action.split("[?#]")[0], post, inputs);
            (BROWSE.matcher(action + " " + form.className() + " " + form.id() + " " + form.attr("role")).find() ? likely : others).add(ask);
        }
        asks.addAll(likely);
        asks.addAll(others);
    }

    private List<String> browsePages(Document home) {
        Set<String> pages = new LinkedHashSet<>();
        for (Element a : home.select("a[href]")) {
            String to = a.absUrl("href").split("#")[0];
            if (ours(to) && !to.endsWith(".torrent") && !to.equals(home.location()) && (BROWSE.matcher(a.text()).find() || BROWSE.matcher(URI.create(to).getPath()).find())) pages.add(to);
        }
        return pages.stream().limit(3).toList();
    }

    private boolean ours(String address) {
        try {
            URI uri = URI.create(address);
            return uri.getHost() != null && uri.getScheme().startsWith("http") && bare(uri.getHost()).equals(bare(root.getHost()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean sameSite(Element link) {
        try {
            String to = URI.create(link.absUrl("href")).getHost();
            return to == null || bare(to).equals(bare(URI.create(link.baseUri()).getHost()));
        } catch (IllegalArgumentException e) {
            return true; // odd characters in the address say nothing about where it leads
        }
    }

    private static String bare(String host) { return host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", ""); }

    // ---- Trying it ----

    private Made attempt(Ask ask, String word) throws IOException, InterruptedException {
        Document page = answer(ask, word);
        Shape shape = direct(page);
        if (shape == null) shape = throughDetails(page, word);
        if (shape == null || shape.titles().stream().noneMatch(t -> has(t, word))) return null;
        // A page that shows the same things whatever it is asked for is not a search.
        String selector = Definition.text(shape.rows().get("selector"));
        List<String> without;
        try {
            without = answer(ask, NONSENSE).select(selector).eachText();
        } catch (IOException e) {
            without = List.of(); // some sites answer "nothing found" with an error
        }
        if (!without.isEmpty() && without.equals(page.select(selector).eachText())) return null;
        return prove(ask, shape, word, false);
    }

    private Document answer(Ask ask, String word) throws IOException, InterruptedException {
        String address = ask.address().replace(WORDS, URLEncoder.encode(word, charset).replace("+", "%20"));
        List<String> pairs = new ArrayList<>();
        ask.inputs().forEach((k, v) -> pairs.add(URLEncoder.encode(k, charset) + "=" + URLEncoder.encode(v.replace(WORDS, word), charset)));
        String form = String.join("&", pairs);
        try {
            return ask.post() ? open(URI.create(address), form) : open(URI.create(form.isEmpty() ? address : address + "?" + form), null);
        } catch (IllegalArgumentException e) {
            throw new IOException("its search has an address that makes no sense", e);
        }
    }

    /** Writes the file, then uses it as a search would. */
    private Made prove(Ask ask, Shape shape, String word, boolean list) throws IOException, InterruptedException {
        Map<String, Object> file = new LinkedHashMap<>(), path = new LinkedHashMap<>(), search = new LinkedHashMap<>();
        file.put("id", id(root));
        file.put("name", name);
        file.put("description", list ? "Added by you. Looks through the list at " + root.getHost() : "Added by you from " + root.getHost());
        file.put("type", "public");
        file.put("encoding", charset.name());
        file.put("links", List.of(root.toString()));
        path.put("path", ask.address().startsWith(root.toString()) ? ask.address().substring(root.toString().length()) : ask.address());
        if (ask.post()) path.put("method", "post");
        search.put("paths", List.of(path));
        if (!ask.inputs().isEmpty()) search.put("inputs", ask.inputs());
        search.put("rows", shape.rows());
        search.put("fields", shape.fields());
        file.put("search", search);
        if (!shape.download().isEmpty()) file.put("download", shape.download());
        String yaml = new Dump(DumpSettings.builder().setDefaultFlowStyle(FlowStyle.BLOCK).setWidth(200).build()).dumpToString(file);

        SiteProvider site = new SiteProvider(Definition.read(yaml), vault, limits);
        List<Result> found = site.search(word);
        for (Result result : found.stream().limit(2).toList()) {
            try {
                site.fetch(result);
                return new Made(yaml, name, found.size(), word, list);
            } catch (IOException e) {
                lastProblem = Providers.reason(e);
            }
        }
        return null;
    }

    static String id(URI site) {
        String id = bare(site.getHost()).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return id.length() > 60 ? id.substring(0, 60) : id;
    }

    // ---- Reading the results ----

    /** Results that link straight to their torrents. */
    private static Shape direct(Document page) {
        for (String kind : TORRENTS) {
            Shape shape = shape(page, kind, false);
            if (shape != null) return shape;
        }
        return null;
    }

    /** Results that lead to a page of their own, with the torrent on it. */
    private Shape throughDetails(Document page, String word) throws InterruptedException {
        Set<String> kinds = new LinkedHashSet<>();
        List<Element> hits = page.select("a[href]").stream().filter(a -> a.text().length() > 4 && has(a.text(), word) && ours(a.absUrl("href")) && !a.attr("href").startsWith("#")).toList();
        for (Element a : hits) {
            String start = commonStart(a.attr("href"));
            if (start != null) kinds.add("a[href^=\"" + start + "\"]");
        }
        for (Element a : hits) {
            for (String c : classes(a)) kinds.add("a." + c);
            if (a.parent() != null && a.parent().tagName().matches("h[1-6]")) kinds.add(a.parent().tagName() + " > a");
        }
        for (String kind : kinds.stream().limit(4).toList()) {
            Shape shape = shape(page, kind, true);
            Element first = shape == null ? null : page.select(kind).stream().filter(a -> has(a.text(), word) && ours(a.absUrl("href"))).findFirst().orElse(null);
            if (first == null) continue;
            try {
                Document details = open(URI.create(first.absUrl("href")), null);
                List<Object> selectors = new ArrayList<>();
                for (String torrent : TORRENTS) if (details.selectFirst(torrent) != null) selectors.add(Map.of("selector", torrent, "attribute", "href"));
                if (!selectors.isEmpty()) return new Shape(shape.rows(), shape.fields(), Map.of("selectors", selectors), shape.titles());
            } catch (IOException | IllegalArgumentException e) {
                lastProblem = null;
            }
        }
        return null;
    }

    /** What the addresses of one kind of page have in common: "/torrent/" of "/torrent/123/a-name". Null when that is too little to go by. */
    private static String commonStart(String href) {
        Matcher host = Pattern.compile("^(https?://[^/]+)?(.*)$").matcher(href);
        if (!host.matches() || host.group(2).contains("\"") || host.group(2).contains("\\")) return null;
        String path = host.group(2).replaceFirst("\\d.*$", "");
        int end = Math.max(path.lastIndexOf('/'), path.lastIndexOf('='));
        return end < 1 ? null : (host.group(1) == null ? "" : host.group(1)) + path.substring(0, end + 1);
    }

    /** {@code kind} selects the link each result has one of. */
    private static Shape shape(Document page, String kind, boolean details) {
        List<Element> rows = rows(page, kind);
        if (rows.isEmpty()) return null;
        String selector = selector(page, rows, kind);
        if (selector == null) return null;
        Map<String, Object> title = title(rows, kind, details);
        if (title == null) return null;
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("title", title);
        boolean isLink = rows.getFirst().is(kind);
        Map<String, Object> link = new LinkedHashMap<>();
        if (!isLink) link.put("selector", kind);
        link.put("attribute", "href");
        fields.put(details ? "details" : kind.equals(MAGNET) ? "magnet" : "download", link);
        fields.putAll(figures(rows));
        Map<String, Object> where = new LinkedHashMap<>();
        where.put("selector", selector);
        where.put("filters", List.of(Map.of("name", "andmatch")));
        return new Shape(where, fields, Map.of(), rows.stream().map(r -> read(title, r)).toList());
    }

    /** The largest element around each link that holds no other result. */
    private static List<Element> rows(Document page, String kind) {
        List<Element> links = page.select(kind);
        if (links.isEmpty() || links.size() > 1000) return List.of();
        Set<Element> rows = new LinkedHashSet<>();
        if (different(links) == 1) {
            Element row = links.getFirst().closest("tr, li, article");
            return row == null ? List.of() : List.of(row);
        }
        for (Element link : links) {
            Element row = link;
            while (row.parent() != null && !row.parent().tagName().equals("body") && different(row.parent().select(kind)) == 1) row = row.parent();
            rows.add(row);
        }
        Map<String, List<Element>> byTag = new LinkedHashMap<>();
        for (Element row : rows) byTag.computeIfAbsent(row.tagName(), t -> new ArrayList<>()).add(row);
        List<Element> most = byTag.values().stream().max(java.util.Comparator.comparingInt(List::size)).orElseThrow();
        return most.size() < rows.size() * MOST ? List.of() : most;
    }

    private static long different(Collection<Element> links) { return links.stream().map(a -> a.attr("href").split("#")[0]).distinct().count(); }

    /** The simplest selector that finds these rows and nothing else. */
    private static String selector(Document page, List<Element> rows, String kind) {
        Element first = rows.getFirst(), parent = first.parent();
        String tag = first.tagName(), has = ":has(" + kind + ")";
        List<String> tries = new ArrayList<>();
        if (first.is(kind)) {
            tries.add(kind);
        } else {
            tries.add(tag + has);
            for (String c : classes(first)) tries.add(tag + "." + c + has);
            if (parent != null) {
                if (parent.id().matches("[A-Za-z][\\w-]*")) tries.add("#" + parent.id() + " > " + tag + has);
                for (String c : classes(parent)) tries.add(parent.tagName() + "." + c + " > " + tag + has);
                tries.add(parent.tagName() + " > " + tag + has);
            }
            tries.add(tag + has + ":not(:has(" + tag + has + "))");
        }
        Set<Element> wanted = new HashSet<>(rows);
        return tries.stream().filter(s -> new HashSet<>(page.select(s)).equals(wanted)).findFirst().orElse(null);
    }

    private static List<String> classes(Element e) { return e.classNames().stream().filter(c -> c.matches("[A-Za-z_][\\w-]*")).toList(); }

    private static Map<String, Object> title(List<Element> rows, String kind, boolean details) {
        // Usually the longest link that is not the torrent itself.
        Map<Element, Element> best = new LinkedHashMap<>();
        for (Element row : rows) {
            Element longest = null;
            for (Element a : row.select("a[href]")) {
                boolean torrent = a.attr("href").startsWith("magnet:") || a.attr("href").contains(".torrent") || !details && a.is(kind);
                if (torrent || !sameSite(a) || a.text().length() < 3 || DULL.matcher(a.text()).matches()) continue;
                if (longest == null || a.text().length() > longest.text().length()) longest = a;
            }
            if (longest != null) best.put(row, longest);
        }
        // Links that say the same in every row are about something else.
        boolean varied = best.values().stream().map(Element::text).distinct().count() > best.size() / 2;
        if (varied && best.size() >= rows.size() * MOST) {
            Set<String> tries = new LinkedHashSet<>();
            for (Element a : best.values().stream().limit(3).toList()) {
                Element parent = a.parent();
                for (String c : classes(a)) tries.add("a." + c);
                String start = commonStart(a.attr("href"));
                if (start != null) tries.add("a[href^=\"" + start + "\"]");
                if (parent == null) continue;
                for (String c : classes(parent)) tries.add(parent.tagName() + "." + c + " > a");
                if (parent.tagName().equals("td")) tries.add("td:nth-child(" + (parent.elementSiblingIndex() + 1) + ") > a");
                else if (parent.tagName().matches("h[1-6]|strong|b")) tries.add(parent.tagName() + " > a");
            }
            tries.add("a");
            String chosen = null;
            long most = 0;
            for (String s : tries) {
                long fits = best.entrySet().stream().filter(e -> e.getKey().selectFirst(s) == e.getValue()).count();
                if (fits > most) { most = fits; chosen = s; }
            }
            if (most >= rows.size() * MOST) {
                String s = chosen;
                boolean cut = best.values().stream().anyMatch(a -> a.text().matches(".*(…|\\.\\.\\.)$")) && rows.stream().map(r -> r.selectFirst(s)).allMatch(a -> a != null && a.attr("title").length() > 3);
                return rule(rows.getFirst().is("a") ? "" : s, cut ? "title" : null);
            }
        }
        boolean isLink = rows.getFirst().is(kind);
        List<Map<String, Object>> tries = new ArrayList<>();
        tries.add(rule(isLink ? "" : kind, null, filter("re_replace", "\\.torrent$", "")));
        if (!isLink) for (String s : List.of("h1", "h2", "h3", "h4", "h5", "[class*=title]", "[class*=name]", "strong", "b", "td:nth-child(1)", "td:nth-child(2)")) tries.add(rule(s, null));
        if (kind.equals(MAGNET)) tries.add(rule(isLink ? "" : kind, "href", filter("querystring", "dn")));
        else if (kind.contains(".torrent")) tries.add(rule(isLink ? "" : kind, "href", filter("re_replace", "\\.torrent.*$", ""), filter("re_replace", "^.*/", ""), filter("urldecode")));
        for (Map<String, Object> rule : tries) {
            List<String> read = rows.stream().map(r -> read(rule, r)).filter(t -> t.length() > 3 && t.matches(".*\\p{L}.*") && !DULL.matcher(t).matches()).toList();
            if (read.size() >= rows.size() * MOST && new HashSet<>(read).size() > read.size() / 2) return rule;
        }
        return null;
    }

    private static Map<String, Object> figures(List<Element> rows) {
        Map<String, Object> fields = new LinkedHashMap<>();
        Integer sizes = null;
        boolean table = rows.getFirst().tagName().equals("tr");
        if (table) {
            for (int i = 0; i < rows.getFirst().childrenSize() && sizes == null; i++) if (fits(rows, cell(i), t -> t.replace('\u00a0', ' ').strip().matches(SIZE))) sizes = i;
        }
        Map<String, Object> spaces = filter("replace", "\u00a0", " ");
        if (sizes != null) fields.put("size", rule("td:nth-child(" + (sizes + 1) + ")", null, spaces));
        else if (fits(rows, Element::text, t -> Pattern.compile(SIZE).matcher(t.replace('\u00a0', ' ')).find())) fields.put("size", rule("", null, spaces, filter("regexp", SIZE)));
        count(fields, "seeders", rows, table, "seed", "s|se|seeds?|seeders?", SEEDS);
        count(fields, "leechers", rows, table, "leech", "l|le|leech(er)?s?|peers?|downloaders?", LEECHES);
        return fields;
    }

    /** Finds a count by its column's heading, by a class name, or by the word in front of it. */
    private static void count(Map<String, Object> fields, String field, List<Element> rows, boolean table, String stem, String heading, String words) {
        Predicate<String> number = t -> t.strip().matches(NUMBER);
        Element head = table && rows.getFirst().closest("table") != null ? rows.getFirst().closest("table").selectFirst("tr") : null;
        if (head != null && !rows.contains(head)) {
            for (int i = 0; i < head.childrenSize(); i++) {
                Element h = head.child(i);
                String about = (h.outerHtml().replaceAll("href=\"[^\"]*\"", "")).toLowerCase(Locale.ROOT);
                if ((h.text().strip().toLowerCase(Locale.ROOT).matches(heading) || about.contains(stem)) && fits(rows, cell(i), number)) {
                    fields.put(field, rule("td:nth-child(" + (i + 1) + ")", null));
                    return;
                }
            }
        }
        String named = "[class*=" + stem + "]";
        if (fits(rows, r -> r.selectFirst(named) == null ? "" : r.selectFirst(named).text(), number)) fields.put(field, rule(named, null));
        else if (fits(rows, Element::text, t -> Pattern.compile(words).matcher(t).find())) fields.put(field, rule("", null, filter("regexp", words)));
    }

    private static Function<Element, String> cell(int i) { return r -> i < r.childrenSize() ? r.child(i).text() : ""; }

    private static boolean fits(List<Element> rows, Function<Element, String> part, Predicate<String> test) { return rows.stream().filter(r -> test.test(part.apply(r))).count() >= rows.size() * MOST; }

    @SafeVarargs
    private static Map<String, Object> rule(String selector, String attribute, Map<String, Object>... filters) {
        Map<String, Object> rule = new LinkedHashMap<>();
        if (!selector.isEmpty()) rule.put("selector", selector);
        if (attribute != null) rule.put("attribute", attribute);
        if (filters.length > 0) rule.put("filters", List.of(filters));
        return rule;
    }

    private static Map<String, Object> filter(String name, String... args) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("name", name);
        if (args.length > 0) filter.put("args", List.of(args));
        return filter;
    }

    private static String read(Map<String, Object> rule, Element row) {
        String selector = Definition.text(rule.get("selector"));
        Element e = selector.isEmpty() ? row : row.selectFirst(selector);
        if (e == null) return "";
        try {
            return Filters.apply(rule.get("filters"), (rule.containsKey("attribute") ? e.attr(Definition.text(rule.get("attribute"))) : e.text()).strip(), Map.of(), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) { // a name that is not properly encoded
            return "";
        }
    }

    private static boolean has(String title, String words) {
        String t = title.toLowerCase(Locale.ROOT);
        return java.util.Arrays.stream(words.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+")).allMatch(t::contains);
    }

    private static String keyWord(String title) {
        return Pattern.compile("\\p{L}{4,}").matcher(title).results().map(java.util.regex.MatchResult::group).filter(w -> !w.equalsIgnoreCase("torrent")).findFirst().orElse(null);
    }
}
