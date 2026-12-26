package app.bytehole.net;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/** Small downloads over HTTP: search answers, feeds and torrent files. */
public final class Web {
    private static final int MAX_BYTES = 32 << 20, MAX_HOPS = 6;
    private static final long MAX_FILE = 256 << 20;
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /** Either a page or file, or a magnet link the address redirected to. */
    public record Reply(byte[] body, String magnet) {
        public String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    private Web() {}

    /** Follows redirects itself, because Jackett and Prowlarr answer some torrent addresses with a redirect to a magnet link. */
    public static Reply get(String address, String... headers) throws IOException, InterruptedException {
        return get(address, null, headers);
    }

    /** Saves a large list to a file. */
    static void save(String address, Path file) throws IOException, InterruptedException { get(address, file); }

    private static Reply get(String address, Path file, String... headers) throws IOException, InterruptedException {
        URI uri = web(address);
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(40)).header("User-Agent", "ByteHole");
            // Keys in headers stay with the address they were meant for.
            if (headers.length > 0 && uri.getHost().equals(web(address).getHost())) request.headers(headers);
            HttpResponse<InputStream> reply = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = reply.body()) {
                if (reply.statusCode() / 100 == 3) {
                    String next = reply.headers().firstValue("Location").orElseThrow(() -> new IOException("it sent an empty redirect"));
                    if (next.regionMatches(true, 0, "magnet:", 0, 7)) return new Reply(null, next);
                    uri = web(uri.resolve(next.replace(" ", "%20")).toString());
                    continue;
                }
                if (reply.statusCode() == 401 || reply.statusCode() == 403) throw new IOException("it refused the request. Check the API key");
                if (reply.statusCode() != 200) throw new IOException("it answered with error " + reply.statusCode());
                if (file != null) {
                    try (OutputStream out = Files.newOutputStream(file)) {
                        byte[] part = new byte[1 << 16];
                        long total = 0;
                        for (int n; (n = in.read(part)) > 0; out.write(part, 0, n)) if ((total += n) > MAX_FILE) throw new IOException("the answer is too large");
                    }
                    return new Reply(null, null);
                }
                byte[] body = in.readNBytes(MAX_BYTES + 1);
                if (body.length > MAX_BYTES) throw new IOException("the answer is too large");
                return new Reply(body, null);
            }
        }
        throw new IOException("it redirects in circles");
    }

    public static String encode(String text) { return URLEncoder.encode(text, StandardCharsets.UTF_8); }

    private static URI web(String address) throws IOException {
        try {
            URI uri = URI.create(address.strip());
            if (uri.getHost() != null && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) return uri;
        } catch (IllegalArgumentException e) {
            // Falls through to the message below.
        }
        throw new IOException("the address is not a web address");
    }
}
