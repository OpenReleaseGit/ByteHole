package app.bytehole.net;

import app.bytehole.core.Json;
import app.bytehole.core.Log;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches and validates search-result thumbnails safely on the server, with bounded caching,
 * strict raster MIME + magic-byte checks, and optional keyless external metadata artwork fallbacks.
 */
public final class Thumbs {
    static final int MAX_BYTES = 6 << 20; // 6 MB cap per picture
    private static final int MAX_HOPS = 4;
    private static final int MAX_IMAGE_ENTRIES = 160;
    private static final long MAX_CACHE_BYTES = 48L << 20;
    private static final int MAX_LOOKUP_ENTRIES = 500;
    private static final long HIT_TTL_MS = 60 * 60_000L;
    private static final long MISS_TTL_MS = 5 * 60_000L;
    private static final long LOOKUP_TTL_MS = 30 * 60_000L;
    private static final Duration IMAGE_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration LOOKUP_TIMEOUT = Duration.ofSeconds(3);
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36 Edg/136.0.0.0";

    private static final Set<String> ALLOWED_TYPES = Set.of("image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif", "image/avif");
    private static final Set<String> ARTICLES = Set.of("the", "a", "an", "by");

    private static final Pattern LEADING_BRACKETS = Pattern.compile("^\\s*(?:\\[[^\\]]{1,40}\\]|\\([^\\)]{1,40}\\))\\s*");
    private static final Pattern FILE_EXT = Pattern.compile("(?i)\\.(?:mkv|mp4|avi|mov|m4v|webm|flac|mp3|m4b|aac|ogg|opus|wav|epub|mobi|azw3?|pdf|cbz|cbr|cb7|djvu|fb2|nsp|xci|nsz|pkg|iso|torrent)$");
    private static final Pattern BRACKET_TAG = Pattern.compile("\\[[^\\]]*\\]|\\{[^\\}]*\\}");
    private static final Pattern PAREN_NOISE = Pattern.compile("(?i)\\((?:(?:19|20)\\d{2}(?:\\s*[-–]\\s*(?:19|20)\\d{2})?|\\d{3,4}p|4k|uhd|flac|mp3|digital|retail|unabridged|abridged|repack|gog|switch|ps[1-5]|xbox|pc|usa|eur|jpn|eng|multi\\d*|web|cd|vinyl|complete|ost|soundtrack|hd|sd|bd|remux|hevc|x26[45]|10bit)[^)]*\\)");
    private static final Pattern CUT_BOUNDARY = Pattern.compile(
            "(?i)(?:(?<![\\p{L}\\d])(?:s\\d{1,2}(?:e\\d{1,3})?|season\\s*\\d+|\\d{1,2}x\\d{2}|ep\\.?\\s*\\d+|episodes?\\s*\\d+|complete\\s+(?:series|season|studio\\s+discography|discography|albums)|"
            + "2160p|1080[pi]|720p|576p|480p|4k|uhd|blu-?ray|bdrip|brrip|bdremux|remux|web-?dl|webrip|dvdrip|hdrip|hdtv|hdcam|x26[45]|h\\.?26[45]|hevc|av1|10-?bit|hdr10?\\+?|atmos|dts-?hd|truehd|dual[\\s._-]?audio|multi[\\s._-]?sub|proper|repack|directors?[\\s._-]cut|extended|"
            + "flac|mp3|320\\s?kbps|256\\s?kbps|v0|alac|ape|opus|ogg|wav|24[\\s._-]?bit|16[\\s._-]?bit|cdrip|vinyl|lossless|hi-?res|discography|anthology|box[\\s._-]?set|unabridged|abridged|audiobook|original\\s+soundtrack|original\\s+score|ost|live\\s+at|sbd|"
            + "fitgirl|dodi|elamigos|codex|skidrow|plaza|rune|tenoke|empress|razor1911|xatab|steamrip|goldberg|gog|pc[\\s._-]game|goty|game\\s+of\\s+the\\s+year|ultimate\\s+edition|definitive\\s+edition|deluxe\\s+edition|complete\\s+edition|v\\d+\\.\\d+|build\\s+\\d{4,}|all\\s+dlcs?|nsp|xci|nsz|ps[1-5]|xbox|nintendo\\s+switch|"
            + "epub|mobi|azw3?|pdf|cbz|cbr|cb7|djvu|fb2|true\\s+pdf|retail|digital|vol\\.?\\s*\\d+|#\\d+|\\d+(?:st|nd|rd|th)\\s+ed(?:ition)?|edition)(?![\\p{L}\\d]))");
    private static final Pattern TRAILING_EPISODE = Pattern.compile("\\s+[-–—]\\s+\\d{1,3}(?:\\s|$).*");
    private static final Pattern INNER_YEAR = Pattern.compile("(?<=\\S\\s)((?:19|20)\\d{2})(?:\\s|$).*");

    /** Validated raster image ready to send to the UI. */
    public record Image(byte[] bytes, String contentType) {}

    /** Raw response returned by a same-site provider image fetcher. */
    public record Raw(byte[] bytes, String contentType, URI finalUri) {}

    /** Callback used only when an image URL is on the same host as the provider that returned it. */
    @FunctionalInterface
    public interface SameSiteFetcher {
        Raw fetch(Result result, URI imageUri) throws IOException, InterruptedException;
    }

    /** External metadata API endpoints (overridable in tests). */
    public record Endpoints(String itunesBase, String tvmazeBase, String openLibraryBase, String openLibraryCoversBase, String steamBase) {}

    public static final Endpoints DEFAULT_ENDPOINTS = new Endpoints(
            "https://itunes.apple.com",
            "https://api.tvmaze.com",
            "https://openlibrary.org",
            "https://covers.openlibrary.org",
            "https://store.steampowered.com"
    );

    private record CachedImage(Image image, long expiresAt) {}
    private record CachedUrl(String url, long expiresAt) {}

    private final Endpoints endpoints;
    private final SameSiteFetcher sameSite;
    private final HttpClient client;
    private final Semaphore concurrency = new Semaphore(6);
    private final Map<String, CachedImage> imageCache = new LinkedHashMap<>(64, 0.75f, true);
    private final Map<String, CachedUrl> lookupCache = new LinkedHashMap<>(128, 0.75f, true);
    private long cachedImageBytes;

    public Thumbs(SameSiteFetcher sameSite) {
        this(DEFAULT_ENDPOINTS, sameSite);
    }

    Thumbs(Endpoints endpoints, SameSiteFetcher sameSite) {
        this.endpoints = endpoints == null ? DEFAULT_ENDPOINTS : endpoints;
        this.sameSite = sameSite;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Whether the UI should display a thumbnail slot (provider image OR eligible external lookup). */
    public static boolean eligible(Result r) {
        return r != null && (!r.image().isEmpty() || Classifier.externalLookupEligible(r));
    }

    /** Resolves and returns a validated raster thumbnail for {@code result}, or null when unavailable. */
    public Image get(Result result) throws InterruptedException {
        if (result == null) return null;

        // 1. Provider-supplied image URL first
        if (!result.image().isEmpty()) {
            Image img = fetchImage(result, result.image());
            if (img != null) return img;
        }

        // 2. Fallback to keyless external metadata artwork lookup when eligible
        if (!Classifier.externalLookupEligible(result)) return null;
        String externalUrl = resolveExternalUrl(result);
        if (externalUrl == null || externalUrl.isEmpty()) return null;
        return fetchImage(null, externalUrl);
    }

    /** A picture from inside a post. The post names the address, so one that leads into the user's own network is refused. */
    Image picture(Result result, String address) throws InterruptedException {
        URI uri = safeHttpUri(address);
        return uri == null || !PostDetails.isPublicHost(uri.getHost()) ? null : fetchImage(result, address);
    }

    // ---- Image fetching + caching + validation ----

    private Image fetchImage(Result sameSiteCandidate, String rawUrl) throws InterruptedException {
        URI uri = safeHttpUri(rawUrl);
        if (uri == null) return null;
        String cacheKey = uri.toString();

        CachedImage cached = getCachedImage(cacheKey);
        if (cached != null) return cached.image();

        concurrency.acquire();
        try {
            cached = getCachedImage(cacheKey);
            if (cached != null) return cached.image();

            Raw raw = null;
            if (sameSiteCandidate != null && sameSite != null) {
                try {
                    raw = sameSite.fetch(sameSiteCandidate, uri);
                } catch (IOException e) {
                    Log.info("Same-site thumbnail fetch failed for " + uri.getHost() + ": " + e);
                }
            }
            if (raw == null) {
                try {
                    raw = downloadImage(uri);
                } catch (IOException e) {
                    Log.info("Thumbnail fetch failed for " + uri.getHost() + ": " + e);
                }
            }

            Image validated = validateRaw(uri, raw);
            putCachedImage(cacheKey, validated);
            return validated;
        } finally {
            concurrency.release();
        }
    }

    private Raw downloadImage(URI start) throws IOException, InterruptedException {
        URI uri = start;
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(IMAGE_TIMEOUT)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "image/avif,image/webp,image/png,image/jpeg,image/gif;q=0.9,*/*;q=0.1")
                    .GET().build();
            HttpResponse<InputStream> res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = res.body()) {
                int code = res.statusCode();
                if (code / 100 == 3) {
                    String location = res.headers().firstValue("Location").orElse(null);
                    if (location == null || location.isBlank()) return null;
                    URI next = safeHttpUri(uri.resolve(location.replace(" ", "%20")).toString());
                    if (next == null || !uri.getHost().equalsIgnoreCase(next.getHost()) && !PostDetails.isPublicHost(next.getHost())) return null;
                    if ("https".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(next.getScheme())) return null;
                    uri = next;
                    continue;
                }
                if (code != 200) return null;
                String ct = res.headers().firstValue("Content-Type").orElse("");
                String mime = baseMime(ct);
                if (!mime.isEmpty() && !ALLOWED_TYPES.contains(mime)) return null;
                byte[] bytes = in.readNBytes(MAX_BYTES + 1);
                if (bytes.length == 0 || bytes.length > MAX_BYTES) return null;
                return new Raw(bytes, ct, uri);
            }
        }
        return null;
    }

    private static Image validateRaw(URI requested, Raw raw) {
        if (raw == null || raw.bytes() == null || raw.bytes().length == 0 || raw.bytes().length > MAX_BYTES) return null;
        if (isInternetArchivePlaceholder(requested, raw.finalUri(), raw.bytes())) return null;
        String type = validImageType(raw.contentType(), raw.bytes());
        return type == null ? null : new Image(raw.bytes(), type);
    }

    /** Detects Internet Archive's generic fallback placeholder when an item has no real thumbnail. */
    static boolean isInternetArchivePlaceholder(URI requested, URI finalUri, byte[] bytes) {
        if (requested == null) return false;
        String reqHost = requested.getHost() == null ? "" : requested.getHost().toLowerCase(Locale.ROOT);
        boolean iaService = reqHost.endsWith("archive.org") && requested.getPath() != null && requested.getPath().startsWith("/services/img/");
        if (!iaService) return false;
        if (finalUri != null && finalUri.getPath() != null) {
            String p = finalUri.getPath().toLowerCase(Locale.ROOT);
            if (p.contains("notfound") || p.contains("glogo") || p.contains("ia_logo") || p.contains("no_image") || p.contains("/images/mediatype_") || p.contains("default.")) {
                return true;
            }
        }
        // IA sometimes serves a tiny 1x1 or placeholder GIF when no thumbnail exists
        return bytes.length < 400;
    }

    /**
     * Validates both declared MIME type (if present, rejecting SVG and HTML) and magic bytes.
     * Returns canonical raster MIME type, or null if invalid/unsafe.
     */
    static String validImageType(String headerContentType, byte[] bytes) {
        if (bytes == null || bytes.length < 12 || bytes.length > MAX_BYTES) return null;
        String declared = baseMime(headerContentType);
        if (!declared.isEmpty() && !ALLOWED_TYPES.contains(declared)) return null;

        String sniffed = sniffMagic(bytes);
        if (sniffed == null) return null;
        if (!declared.isEmpty()) {
            String normDeclared = declared.equals("image/jpg") ? "image/jpeg" : declared;
            if (!normDeclared.equals(sniffed)) return null;
        }
        return sniffed;
    }

    private static String sniffMagic(byte[] b) {
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) return "image/png";
        if (b.length >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8' && (b[4] == '7' || b[4] == '9') && b[5] == 'a') return "image/gif";
        if (b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "image/webp";
        if (b.length >= 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            String brand = new String(b, 8, 4, StandardCharsets.US_ASCII);
            if (brand.equals("avif") || brand.equals("avis") || brand.equals("mif1")) return "image/avif";
        }
        return null;
    }

    private static String baseMime(String ct) {
        if (ct == null || ct.isBlank()) return "";
        int semi = ct.indexOf(';');
        return (semi >= 0 ? ct.substring(0, semi) : ct).strip().toLowerCase(Locale.ROOT);
    }

    private CachedImage getCachedImage(String key) {
        long now = System.currentTimeMillis();
        synchronized (imageCache) {
            CachedImage entry = imageCache.get(key);
            if (entry == null) return null;
            if (entry.expiresAt() <= now) {
                removeImageEntry(key);
                return null;
            }
            return entry;
        }
    }

    private void putCachedImage(String key, Image img) {
        long ttl = img != null ? HIT_TTL_MS : MISS_TTL_MS;
        long now = System.currentTimeMillis();
        synchronized (imageCache) {
            removeImageEntry(key);
            imageCache.put(key, new CachedImage(img, now + ttl));
            if (img != null) cachedImageBytes += img.bytes().length;
            Iterator<Map.Entry<String, CachedImage>> it = imageCache.entrySet().iterator();
            while (it.hasNext() && (imageCache.size() > MAX_IMAGE_ENTRIES || cachedImageBytes > MAX_CACHE_BYTES)) {
                Map.Entry<String, CachedImage> oldest = it.next();
                if (oldest.getValue().image() != null) cachedImageBytes -= oldest.getValue().image().bytes().length;
                it.remove();
            }
        }
    }

    private void removeImageEntry(String key) {
        CachedImage old = imageCache.remove(key);
        if (old != null && old.image() != null) cachedImageBytes -= old.image().bytes().length;
    }

    // ---- Keyless external metadata artwork lookup ----

    String resolveExternalUrl(Result r) throws InterruptedException {
        String clean = cleanTitle(r.title(), r.type(), r.sub());
        if (clean.length() < 2) return null;
        String group = lookupGroup(r);
        String key = group + "|" + clean.toLowerCase(Locale.ROOT) + "|" + r.year();

        long now = System.currentTimeMillis();
        synchronized (lookupCache) {
            CachedUrl hit = lookupCache.get(key);
            if (hit != null && hit.expiresAt() > now) return hit.url();
        }

        concurrency.acquire();
        String url = "";
        try {
            synchronized (lookupCache) {
                CachedUrl hit = lookupCache.get(key);
                if (hit != null && hit.expiresAt() > System.currentTimeMillis()) return hit.url();
            }
            url = switch (group) {
                case "movie" -> lookupItunes(clean, r.year(), "movie", "movie", false);
                case "tv" -> {
                    String found = lookupTvMaze(clean, r.year());
                    yield found != null ? found : lookupItunes(clean, r.year(), "tvShow", "tvSeason", true);
                }
                case "audiobook" -> lookupItunes(clean, r.year(), "audiobook", "", true);
                case "podcast" -> lookupItunes(clean, r.year(), "podcast", "", true);
                case "music" -> lookupItunes(clean, r.year(), "music", "album", true);
                case "book" -> lookupOpenLibrary(clean, r.year());
                case "game" -> lookupSteam(clean, r.year());
                default -> null;
            };
            if (url == null) url = "";
        } catch (IOException | RuntimeException e) {
            Log.info("Artwork lookup (" + group + ") failed for '" + clean + "': " + e);
            url = "";
        } finally {
            concurrency.release();
        }

        synchronized (lookupCache) {
            lookupCache.put(key, new CachedUrl(url, System.currentTimeMillis() + (url.isEmpty() ? MISS_TTL_MS : LOOKUP_TTL_MS)));
            Iterator<String> it = lookupCache.keySet().iterator();
            while (it.hasNext() && lookupCache.size() > MAX_LOOKUP_ENTRIES) {
                it.next();
                it.remove();
            }
        }
        return url.isEmpty() ? null : url;
    }

    private static String lookupGroup(Result r) {
        return switch (r.type()) {
            case VIDEO -> (Classifier.Subtype.TV_SERIES.label.equalsIgnoreCase(r.sub()) || Classifier.Subtype.ANIME.label.equalsIgnoreCase(r.sub())) ? "tv" : "movie";
            case AUDIO -> Classifier.Subtype.AUDIOBOOK.label.equalsIgnoreCase(r.sub()) ? "audiobook"
                    : Classifier.Subtype.PODCAST.label.equalsIgnoreCase(r.sub()) ? "podcast" : "music";
            case BOOK -> "book";
            case GAME -> "game";
            default -> "";
        };
    }

    private String lookupItunes(String clean, int year, String media, String entity, boolean useCollection) throws IOException, InterruptedException {
        StringBuilder url = new StringBuilder(endpoints.itunesBase())
                .append("/search?media=").append(Web.encode(media))
                .append("&limit=5&term=").append(Web.encode(clean));
        if (!entity.isEmpty()) url.append("&entity=").append(Web.encode(entity));
        Object parsed = getJson(url.toString());
        if (!(parsed instanceof Map<?, ?> root)) return null;
        double bestScore = 0;
        String bestArt = null;
        for (Map<String, Object> item : Json.objects(root.get("results"))) {
            String title = str(useCollection ? item.get("collectionName") : item.get("trackName"));
            if (title.isEmpty()) title = str(item.get("trackName"));
            String artist = str(item.get("artistName"));
            String art = str(item.get("artworkUrl100"));
            if (title.isEmpty() || art.isEmpty()) continue;
            int candYear = parseYearPrefix(str(item.get("releaseDate")));
            double score = titleSimilarity(clean, title, year, candYear);
            if (!artist.isEmpty()) {
                score = Math.max(score, titleSimilarity(clean, artist + " " + title, year, candYear));
                if (media.equals("music")) score = Math.max(score, titleSimilarity(clean, artist, 0, 0) * 0.9);
            }
            if (score > bestScore) {
                bestScore = score;
                bestArt = art.replace("100x100bb", "600x600bb");
            }
        }
        return bestScore >= 0.62 ? bestArt : null;
    }

    private String lookupTvMaze(String clean, int year) throws IOException, InterruptedException {
        Object parsed = getJson(endpoints.tvmazeBase() + "/search/shows?q=" + Web.encode(clean));
        double bestScore = 0;
        String bestArt = null;
        for (Map<String, Object> entry : Json.objects(parsed)) {
            if (!(entry.get("show") instanceof Map<?, ?> show)) continue;
            String name = str(show.get("name"));
            if (!(show.get("image") instanceof Map<?, ?> img)) continue;
            String art = str(img.get("original"));
            if (art.isEmpty()) art = str(img.get("medium"));
            if (name.isEmpty() || art.isEmpty()) continue;
            int candYear = parseYearPrefix(str(show.get("premiered")));
            double score = titleSimilarity(clean, name, year, candYear);
            if (score > bestScore) {
                bestScore = score;
                bestArt = art;
            }
        }
        return bestScore >= 0.62 ? bestArt : null;
    }

    private String lookupOpenLibrary(String clean, int year) throws IOException, InterruptedException {
        Object parsed = getJson(endpoints.openLibraryBase() + "/search.json?q=" + Web.encode(clean) + "&limit=5&fields=title,author_name,first_publish_year,cover_i");
        if (!(parsed instanceof Map<?, ?> root)) return null;
        double bestScore = 0;
        long bestCover = 0;
        for (Map<String, Object> doc : Json.objects(root.get("docs"))) {
            String title = str(doc.get("title"));
            long coverId = Search.number(doc.get("cover_i"));
            if (title.isEmpty() || coverId <= 0) continue;
            int candYear = (int) Math.max(0, Search.number(doc.get("first_publish_year")));
            double score = titleSimilarity(clean, title, year, candYear);
            if (doc.get("author_name") instanceof List<?> authors && !authors.isEmpty()) {
                String firstAuthor = str(authors.getFirst());
                if (!firstAuthor.isEmpty()) score = Math.max(score, titleSimilarity(clean, title + " " + firstAuthor, year, candYear));
            }
            if (score > bestScore) {
                bestScore = score;
                bestCover = coverId;
            }
        }
        return bestScore >= 0.62 && bestCover > 0 ? endpoints.openLibraryCoversBase() + "/b/id/" + bestCover + "-L.jpg" : null;
    }

    private String lookupSteam(String clean, int year) throws IOException, InterruptedException {
        Object parsed = getJson(endpoints.steamBase() + "/api/storesearch/?term=" + Web.encode(clean) + "&l=english&cc=US");
        if (!(parsed instanceof Map<?, ?> root)) return null;
        double bestScore = 0;
        String bestArt = null;
        for (Map<String, Object> item : Json.objects(root.get("items"))) {
            String name = str(item.get("name"));
            String art = str(item.get("tiny_image"));
            if (name.isEmpty() || art.isEmpty()) continue;
            double score = titleSimilarity(clean, name, 0, 0);
            if (score > bestScore) {
                bestScore = score;
                bestArt = art;
            }
        }
        return bestScore >= 0.62 ? bestArt : null;
    }

    private Object getJson(String url) throws IOException, InterruptedException {
        URI uri = safeHttpUri(url);
        if (uri == null) return null;
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(LOOKUP_TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<InputStream> res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = res.body()) {
            if (res.statusCode() != 200) return null;
            byte[] body = in.readNBytes(512 << 10);
            return Json.parse(new String(body, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ---- Title Cleaning & Similarity ----

    /** Strips release metadata, codecs, groups, brackets, and episode tags from a torrent title for accurate lookup. */
    static String cleanTitle(String rawTitle, Type type, String sub) {
        if (rawTitle == null || rawTitle.isBlank()) return "";
        String s = FILE_EXT.matcher(rawTitle.strip()).replaceFirst("");
        while (true) {
            String next = LEADING_BRACKETS.matcher(s).replaceFirst("");
            if (next.equals(s)) break;
            s = next;
        }
        s = BRACKET_TAG.matcher(s).replaceAll(" ");
        s = PAREN_NOISE.matcher(s).replaceAll(" ");
        s = s.replace('_', ' ');
        // Replace dot separators when the title looks dot-delimited (e.g. "Breaking.Bad.S01E01")
        if (s.indexOf('.') >= 0 && !s.contains(" ")) s = s.replace('.', ' ');
        else s = s.replaceAll("(?<=\\p{L})\\.(?=\\p{L})", " ");

        Matcher cut = CUT_BOUNDARY.matcher(s);
        if (cut.find() && cut.start() > 1) s = s.substring(0, cut.start());

        if (type == Type.VIDEO) {
            s = TRAILING_EPISODE.matcher(s).replaceFirst("");
        }
        int maxYear = java.time.Year.now().getValue() + 2;
        Matcher yearCut = INNER_YEAR.matcher(s);
        if (yearCut.find() && yearCut.start() > 1) {
            int y = Integer.parseInt(yearCut.group(1));
            if (y >= 1920 && y <= maxYear) s = s.substring(0, yearCut.start());
        }

        s = s.replaceAll("[()\\[\\]{}|/\\\\]+", " ")
                .replaceAll("\\s+", " ")
                .replaceAll("[\\s\\-–—:.,]+$", "")
                .replaceAll("^[\\s\\-–—:.,]+", "")
                .strip();
        if (s.length() > 64) {
            int space = s.lastIndexOf(' ', 64);
            s = (space > 12 ? s.substring(0, space) : s.substring(0, 64)).strip();
        }
        return s;
    }

    /** Computes token similarity (0..1+) with year bonus/penalty so mismatched covers are rejected. */
    static double titleSimilarity(String cleanQuery, String candidate, int expectedYear, int candidateYear) {
        List<String> q = significantTokens(cleanQuery);
        List<String> c = significantTokens(candidate);
        if (q.isEmpty() || c.isEmpty()) return 0;

        Set<String> cSet = new HashSet<>(c);
        int matched = 0;
        for (String w : q) {
            if (cSet.contains(w)) matched++;
        }
        if (matched == 0) return 0;
        double recall = (double) matched / q.size();
        double precision = (double) matched / c.size();
        if (recall < 0.55) return 0;
        double score = 2.0 * recall * precision / (recall + precision);

        // Boost exact multi-word prefix matches (e.g. "elden ring" vs "elden ring shadow of the erdtree")
        if (q.size() >= 2 && c.size() >= q.size() && c.subList(0, q.size()).equals(q)) {
            score = Math.max(score, 0.80);
        }
        if (expectedYear > 0 && candidateYear > 0) {
            int diff = Math.abs(expectedYear - candidateYear);
            if (diff <= 1) score += 0.20;
            else if (diff == 2) score += 0.05;
            else if (diff >= 5 && !(recall == 1.0 && precision == 1.0)) score -= 0.25;
        }
        return score;
    }

    private static List<String> significantTokens(String text) {
        List<String> words = Classifier.normalizedWords(text);
        List<String> filtered = new ArrayList<>(words.size());
        for (String w : words) if (!ARTICLES.contains(w)) filtered.add(w);
        return filtered.isEmpty() ? words : filtered;
    }

    private static int parseYearPrefix(String date) {
        if (date == null || date.length() < 4) return 0;
        String head = date.substring(0, 4);
        return head.matches("(19|20)\\d{2}") ? Integer.parseInt(head) : 0;
    }

    private static String str(Object value) { return value == null ? "" : value.toString().strip(); }

    private static URI safeHttpUri(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            URI uri = URI.create(raw.strip().replace(" ", "%20"));
            if (uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) return uri;
        } catch (IllegalArgumentException ignored) {
            // Invalid URI
        }
        return null;
    }
}
