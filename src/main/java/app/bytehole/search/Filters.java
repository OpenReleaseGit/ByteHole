package app.bytehole.search;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAccessor;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.parser.Parser;

/** The small text changes a site definition can ask for, one after the other. */
final class Filters {
    private static final Pattern AGO = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(sec|min|hour|hr|h|day|d|week|w|month|mo|year|yr|y|m|s)");

    private Filters() {}

    static String apply(Object filters, String value, Map<String, Object> values, Charset charset) {
        for (Object each : Definition.list(filters)) {
            Map<String, Object> filter = Definition.map(each);
            List<String> args = Definition.list(filter.get("args")).stream().map(a -> Template.fill(Definition.text(a), values)).toList();
            value = apply(Definition.text(filter.get("name")), args, value, charset);
        }
        return value;
    }

    private static String apply(String name, List<String> args, String value, Charset charset) {
        String a = args.isEmpty() ? "" : args.get(0), b = args.size() < 2 ? "" : args.get(1);
        return switch (name) {
            case "append" -> value + a;
            case "prepend" -> a + value;
            case "tolower" -> value.toLowerCase(Locale.ROOT);
            case "toupper" -> value.toUpperCase(Locale.ROOT);
            case "trim" -> a.isEmpty() ? value.strip() : trim(value, a.charAt(0));
            case "replace" -> value.replace(a, b);
            case "re_replace" -> Pattern.compile(a).matcher(value).replaceAll(b);
            case "regexp" -> {
                Matcher m = Pattern.compile(a).matcher(value);
                yield !m.find() ? "" : m.groupCount() > 0 && m.group(1) != null ? m.group(1) : m.groupCount() > 0 ? "" : m.group();
            }
            case "split" -> {
                String[] parts = value.split(Pattern.quote(a), -1);
                int n = Integer.parseInt(b.strip());
                if (n < 0) n += parts.length;
                yield n >= 0 && n < parts.length ? parts[n] : "";
            }
            case "querystring" -> {
                int q = value.indexOf('?');
                for (String pair : value.substring(q + 1).split("&")) if (pair.startsWith(a + "=")) yield URLDecoder.decode(pair.substring(a.length() + 1), charset);
                yield "";
            }
            case "urlencode" -> URLEncoder.encode(value, charset);
            case "urldecode" -> URLDecoder.decode(value, charset);
            case "htmldecode" -> Parser.unescapeEntities(value, false);
            case "htmlencode" -> org.jsoup.nodes.Entities.escape(value);
            case "validfilename" -> value.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
            case "diacritics" -> Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
            case "validate" -> {
                List<String> known = List.of(a.toLowerCase(Locale.ROOT).split("[,\\s/]+"));
                yield String.join(",", java.util.Arrays.stream(value.toLowerCase(Locale.ROOT).split("[,\\s/)(.;\\[\\]\"|:]+")).filter(known::contains).toList());
            }
            case "dateparse", "timeparse" -> date(value, a);
            case "timeago", "reltime", "fuzzytime" -> fuzzy(value);
            case "strdump", "hexdump" -> value;
            default -> throw new IllegalArgumentException("the filter " + name + " is not supported");
        };
    }

    private static String trim(String value, char c) {
        int from = 0, to = value.length();
        while (from < to && value.charAt(from) == c) from++;
        while (to > from && value.charAt(to - 1) == c) to--;
        return value.substring(from, to);
    }

    /** Reads a date in a .NET pattern, as current definitions use, or in Go's sample-date style. Text it cannot read stays as it is. */
    static String date(String value, String layout) {
        String pattern = layout;
        if (layout.contains("2006") || layout.contains("Jan") || layout.contains("15:04")) {
            for (String[] go : new String[][] {{"2006", "yyyy"}, {"January", "MMMM"}, {"Jan", "MMM"}, {"Monday", "dddd"}, {"Mon", "ddd"}, {"MST", "zzz"}, {"-07:00", "zzz"}, {"-0700", "zz"},
                    {"01", "MM"}, {"02", "dd"}, {"15", "HH"}, {"03", "hh"}, {"04", "mm"}, {"05", "ss"}, {"06", "yy"}, {"PM", "tt"}}) pattern = pattern.replace(go[0], go[1]);
            pattern = pattern.replaceAll("(?<![\\w])2(?![\\w])", "d").replaceAll("(?<![\\w])1(?![\\w])", "M");
        }
        pattern = pattern.replace("dddd", "EEEE").replace("ddd", "EEE").replace("zzz", "XXX").replaceAll("(?<!X)zz?(?!X)", "XX").replace("tt", "a").replace("yyyy", "uuuu").replaceAll("(?<!u)yy(?!u)", "uu");
        try {
            LocalDate today = LocalDate.now(ZoneOffset.UTC);
            DateTimeFormatter format = new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(pattern).toFormatter(Locale.ENGLISH);
            TemporalAccessor read = format.parse(value.strip());
            LocalDate day = read.query(java.time.temporal.TemporalQueries.localDate());
            LocalTime time = read.query(java.time.temporal.TemporalQueries.localTime());
            if (day == null) {
                int year = read.isSupported(ChronoField.YEAR) ? read.get(ChronoField.YEAR) : today.getYear();
                day = read.isSupported(ChronoField.MONTH_OF_YEAR) ? LocalDate.of(year, read.get(ChronoField.MONTH_OF_YEAR), read.isSupported(ChronoField.DAY_OF_MONTH) ? read.get(ChronoField.DAY_OF_MONTH) : 1) : today;
            }
            ZoneOffset zone = read.query(java.time.temporal.TemporalQueries.offset());
            return stamp(OffsetDateTime.of(day, time == null ? LocalTime.MIDNIGHT : time, zone == null ? ZoneOffset.UTC : zone).toInstant());
        } catch (DateTimeException | IllegalArgumentException e) {
            return value;
        }
    }

    private static String fuzzy(String value) {
        String text = value.toLowerCase(Locale.ROOT).strip();
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        if (text.contains("now")) return stamp(now.toInstant());
        if (text.startsWith("today")) return stamp(now.truncatedTo(ChronoUnit.DAYS).toInstant());
        if (text.startsWith("yesterday")) return stamp(now.truncatedTo(ChronoUnit.DAYS).minusDays(1).toInstant());
        if (text.matches("\\d{9,10}")) return stamp(Instant.ofEpochSecond(Long.parseLong(text)));
        Matcher m = AGO.matcher(text);
        double seconds = 0;
        while (m.find()) {
            seconds += Double.parseDouble(m.group(1)) * switch (m.group(2)) {
                case "sec", "s" -> 1;
                case "min", "m" -> 60;
                case "hour", "hr", "h" -> 3600;
                case "day", "d" -> 86_400;
                case "week", "w" -> 604_800;
                case "month", "mo" -> 2_629_746;
                default -> 31_556_952;
            };
        }
        return seconds == 0 ? value : stamp(now.minusSeconds((long) seconds).toInstant());
    }

    private static String stamp(Instant when) { return DateTimeFormatter.RFC_1123_DATE_TIME.format(when.atOffset(ZoneOffset.UTC)); }
}
