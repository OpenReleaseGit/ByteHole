package app.bytehole.search;

import java.math.BigInteger;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The fingerprint that tells whether two results are the same torrent. */
public final class InfoHash {
    private static final Pattern IN_MAGNET = Pattern.compile("(?i)[?&]xt=urn:btih:([a-z0-9]+)");
    private static final String BASE32 = "abcdefghijklmnopqrstuvwxyz234567";

    private InfoHash() {}

    /** The hash in a magnet link, as 40 lower case hex digits, or null. */
    public static String of(String magnet) {
        Matcher m = IN_MAGNET.matcher(magnet);
        return m.find() ? normal(m.group(1)) : null;
    }

    /** Older links write the hash in base 32; both forms come out as hex. */
    static String normal(String hash) {
        String h = hash.strip().toLowerCase(Locale.ROOT);
        if (h.matches("[0-9a-f]{40}")) return h;
        if (!h.matches("[a-z2-7]{32}")) return null;
        BigInteger n = BigInteger.ZERO;
        for (char c : h.toCharArray()) n = n.shiftLeft(5).or(BigInteger.valueOf(BASE32.indexOf(c)));
        return String.format("%040x", n);
    }

    /** A magnet link for a hash, carrying the title for the moment before the file list arrives. */
    public static String magnet(String hash, String title) {
        return "magnet:?xt=urn:btih:" + hash + "&dn=" + URLEncoder.encode(title, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
