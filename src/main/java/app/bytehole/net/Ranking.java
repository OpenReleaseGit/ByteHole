package app.bytehole.net;

import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import java.text.Normalizer;
import java.time.Year;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Puts search results in order: how well the title fits what was typed, then how likely the download is to work. */
final class Ranking {
    private static final Pattern HASH = Pattern.compile("(?i)xt=urn:btih:([a-z0-9]+)");
    /** Builds that rarely suit the Windows PC the app runs on. They sink a little unless asked for by name. */
    private static final List<String> OTHER_MACHINES = List.of("arm", "arm64", "aarch64", "armhf", "riscv64", "ppc64le", "ppc64el", "s390x", "i386", "i686", "macos", "mac", "source");

    private Ranking() {}

    /** Best first, with the same torrent from two places shown once. */
    static List<Result> rank(String query, Collection<Result> results) {
        List<String> wanted = words(query);
        Map<Result, Double> scores = new HashMap<>();
        for (Result r : results) scores.computeIfAbsent(r, x -> score(wanted, x));
        List<Result> ordered = new ArrayList<>(scores.keySet());
        ordered.sort(Comparator.<Result>comparingDouble(scores::get).reversed().thenComparing(Comparator.comparingInt(Result::seeds).reversed())
                .thenComparing(Result::title, Comparator.reverseOrder()).thenComparing(Result::link));
        Map<String, Result> unique = new LinkedHashMap<>();
        for (Result r : ordered) unique.putIfAbsent(identity(r), r);
        return List.copyOf(unique.values());
    }

    private static String identity(Result r) {
        Matcher hash = HASH.matcher(r.link());
        if (hash.find()) return hash.group(1).toLowerCase(Locale.ROOT);
        return r.size() > 0 ? String.join(" ", words(r.title())) + "/" + r.size() : r.link();
    }

    static double score(List<String> wanted, Result r) {
        List<String> title = words(r.title());
        double fit = 0;
        for (String word : wanted) fit += fit(word, title);
        double score = wanted.isEmpty() ? 0 : 60 * fit / wanted.size();
        int extra = Math.max(0, title.size() - wanted.size());
        if (!wanted.isEmpty() && Collections.indexOfSubList(title, wanted) >= 0) score += title.subList(0, wanted.size()).equals(wanted) ? 23 : 15;
        score -= Math.min(12, extra * 0.8);

        // A source that does not count seeds serves the files itself, so those are a safe bet.
        score += r.seeds() < 0 ? 10 : r.seeds() == 0 ? -25 : Math.min(20, 8 * Math.log10(1 + r.seeds()));
        if (r.popularity() > 0) score += Math.min(15, 3 * Math.log10(1 + r.popularity()));
        if (!r.license().isEmpty()) score += 3;
        if (r.type() == Type.SYSTEM || r.type() == Type.SOFTWARE) {
            if (r.year() > 0) score -= Math.clamp(2L * (Year.now().getValue() - r.year()), 0, 10);
            if (title.stream().anyMatch(w -> OTHER_MACHINES.contains(w) && !wanted.contains(w))) score -= 6;
        }
        return score;
    }

    private static double fit(String word, List<String> title) {
        double best = 0;
        for (String t : title) {
            if (t.equals(word)) return 1;
            if (t.startsWith(word)) best = Math.max(best, 0.8);
            else if (word.length() > 3 && t.contains(word)) best = Math.max(best, 0.5);
        }
        return best;
    }

    /** Lower case words without accents or punctuation. */
    static List<String> words(String text) {
        String plain = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT)
                .replaceAll("['’]", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return plain.isEmpty() ? List.of() : Arrays.asList(plain.split(" "));
    }
}
