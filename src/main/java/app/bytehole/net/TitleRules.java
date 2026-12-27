package app.bytehole.net;

import app.bytehole.net.Classifier.Platform;
import app.bytehole.net.Classifier.Subtype;
import app.bytehole.net.Search.Type;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * What a title alone says about a result: the kind of thing it is, the computers it runs on, and short facts worth
 * showing. The rules are plain text under {@code /classify}, so the library grows without touching code; the format is
 * described in {@code /classify/README.txt}.
 */
public final class TitleRules {
    private static final int MOST_TAGS = 6;
    private static final int REMEMBERED = 4000;

    /**
     * {@code type} is null when the title says nothing; {@code strong} when a cue settles it rather than votes for it;
     * {@code guessed} when no platform is named and the ones given only follow from something like "x64".
     */
    public record Facts(Type type, boolean strong, Subtype subtype, Set<Platform> platforms, boolean guessed, List<String> tags) {
        static final Facts NONE = new Facts(null, false, Subtype.NONE, Set.of(), false, List.of());
    }

    record Rule(Pattern cue, Type type, boolean strong, Subtype subtype, List<String> tags, Set<Platform> platforms, boolean suggests) {}

    private static final List<Rule> RULES = load();
    private static final Map<String, Facts> SEEN = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Facts> eldest) {
            return size() > REMEMBERED;
        }
    });

    private TitleRules() {}

    public static int size() {
        return RULES.size();
    }

    public static Facts read(String title) {
        if (title == null || title.isBlank()) return Facts.NONE;
        return SEEN.computeIfAbsent(title, TitleRules::work);
    }

    private static Facts work(String title) {
        Type settled = null;
        Subtype settledSub = Subtype.NONE;
        Map<Type, Integer> votes = new EnumMap<>(Type.class);
        Map<Type, Subtype> voted = new EnumMap<>(Type.class);
        Type leading = null;
        Subtype loose = Subtype.NONE;
        Set<Platform> named = EnumSet.noneOf(Platform.class);
        Set<Platform> suggested = EnumSet.noneOf(Platform.class);
        Set<String> tags = new LinkedHashSet<>();
        for (Rule rule : RULES) {
            if (!rule.cue.matcher(title).find()) continue;
            if (rule.type != null) {
                if (rule.strong && settled == null) {
                    settled = rule.type;
                    settledSub = rule.subtype;
                }
                int count = votes.merge(rule.type, 1, Integer::sum);
                if (rule.subtype != Subtype.NONE) voted.putIfAbsent(rule.type, rule.subtype);
                if (leading == null || count > votes.get(leading)) leading = rule.type;
            } else if (rule.subtype != Subtype.NONE && loose == Subtype.NONE) {
                loose = rule.subtype;
            }
            (rule.suggests ? suggested : named).addAll(rule.platforms);
            tags.addAll(rule.tags);
        }
        Type type = settled != null ? settled : leading;
        Subtype subtype = Subtype.NONE;
        if (type != null) {
            subtype = settled != null && settledSub != Subtype.NONE ? settledSub : voted.getOrDefault(type, Subtype.NONE);
        }
        if (subtype == Subtype.NONE) subtype = loose;
        Set<Platform> platforms = named.isEmpty() ? suggested : named;
        List<String> kept = tags.stream().limit(MOST_TAGS).toList();
        if (type == null && platforms.isEmpty() && kept.isEmpty() && subtype == Subtype.NONE) return Facts.NONE;
        return new Facts(type, settled != null, subtype, Collections.unmodifiableSet(platforms), named.isEmpty(), kept);
    }

    /**
     * The sub-filters a result belongs under. Software, games and systems are listed under every platform the title
     * names, so a "WIN/MAC" plugin is found under both Windows and macOS as well as under audio plugins.
     */
    public static List<String> subs(Search.Result r) {
        Set<String> subs = new LinkedHashSet<>();
        boolean runs = r.type() == Type.SOFTWARE || r.type() == Type.GAME || r.type() == Type.SYSTEM;
        Facts facts = read(r.title());
        boolean placed = !r.sub().isBlank() && !r.sub().equals(Subtype.PLUGIN.label);
        Set<Platform> platforms = runs && !(facts.guessed() && placed) ? facts.platforms() : Set.of();
        if (!r.sub().isBlank() && !(platforms.size() > 1 && r.sub().equals(Platform.CROSS_PLATFORM.label))) subs.add(r.sub());
        for (Platform p : platforms) subs.add(r.type() == Type.GAME && p == Platform.WINDOWS ? "PC" : p.label);
        return List.copyOf(subs);
    }

    public static List<String> tags(Search.Result r) {
        return read(r.title()).tags();
    }

    private static List<Rule> load() {
        List<Rule> rules = new ArrayList<>();
        for (String file : lines("/classify/index")) {
            int number = 0;
            for (String line : lines("/classify/" + file)) {
                number++;
                try {
                    Rule rule = parse(line);
                    if (rule != null) rules.add(rule);
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException(file + " line " + number + ": " + e.getMessage(), e);
                }
            }
        }
        return List.copyOf(rules);
    }

    private static List<String> lines(String resource) {
        try (InputStream in = TitleRules.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("Missing " + resource);
            List<String> lines = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                for (String line; (line = reader.readLine()) != null; ) lines.add(line.strip());
            }
            return lines;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Rule parse(String line) {
        if (line.isEmpty() || line.startsWith("#")) return null;
        int arrow = line.lastIndexOf("->");
        if (arrow < 0) throw new IllegalArgumentException("no \"->\"");
        String[] says = line.substring(arrow + 2).split("/", -1);
        if (says.length != 4) throw new IllegalArgumentException("expected type / sub / tags / platforms");

        StringBuilder cues = new StringBuilder();
        for (String cue : line.substring(0, arrow).split("\\s+\\|\\s+")) {
            cue = cue.strip();
            if (cue.isEmpty()) continue;
            if (cues.length() > 0) cues.append('|');
            cues.append(cue.startsWith("re:") ? cue.substring(3) : literal(cue));
        }
        if (cues.length() == 0) throw new IllegalArgumentException("no cue");
        Pattern pattern;
        try {
            pattern = Pattern.compile("(?<![\\p{L}\\p{N}])(?:" + cues + ")(?![\\p{L}\\p{N}])",
                    Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException(e.getDescription());
        }

        String kind = says[0].strip();
        boolean strong = kind.endsWith("!");
        if (strong) kind = kind.substring(0, kind.length() - 1).strip();
        Type type = kind.isEmpty() ? null : Type.valueOf(kind.toUpperCase(Locale.ROOT));

        Subtype subtype = Subtype.NONE;
        String sub = says[1].strip();
        if (!sub.isEmpty()) {
            subtype = null;
            for (Subtype s : Subtype.values()) if (s.label.equalsIgnoreCase(sub)) subtype = s;
            if (subtype == null) throw new IllegalArgumentException("unknown kind \"" + sub + "\"");
        }

        List<String> tags = new ArrayList<>();
        for (String tag : says[2].split(",")) if (!tag.isBlank()) tags.add(tag.strip());

        String where = says[3].strip();
        boolean suggests = where.endsWith("?");
        if (suggests) where = where.substring(0, where.length() - 1);
        Set<Platform> platforms = EnumSet.noneOf(Platform.class);
        for (String name : where.split("\\+")) if (!name.isBlank()) platforms.add(Platform.valueOf(name.strip().toUpperCase(Locale.ROOT)));
        return new Rule(pattern, type, strong, subtype, List.copyOf(tags), platforms, suggests);
    }

    /** A cue as written: every character for itself, and a space for any of the marks release names put between words. */
    private static String literal(String cue) {
        StringBuilder out = new StringBuilder();
        for (String word : cue.split("\\s+")) {
            if (out.length() > 0) out.append("[\\s._-]+");
            out.append(Pattern.quote(word));
        }
        return out.toString();
    }
}
