package app.bytehole.ai;

import app.bytehole.engine.SessionView;
import app.bytehole.engine.TorrentView;
import app.bytehole.engine.TorrentView.FileView;
import app.bytehole.engine.TorrentView.Phase;
import app.bytehole.net.Classifier;
import app.bytehole.net.Classifier.Subtype;
import app.bytehole.net.Search;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The ship's sense of humour: decides when a joke is due and has one ready. A new download can set one off, by what kind
 * of thing it is, and so can a long silence. Nothing is said about downloads that were there when the app started.
 */
final class Banter {
    /** What a joke is about, in words for ChatGPT, and the app's own jokes about it. */
    enum Topic {
        ADULT("the crew member just started downloading an adult video",
                "Boss, is that porn on our servers?",
                "Cadet, this is a shared ship, , we can all see the download list.",
                "Houston, , we have a situation, and it is not safe for work.",
                "Boss, I am a highly advanced computer, , and this is what we are using me for?",
                "Closing the cabin blinds, , you're welcome, Commander.",
                "Cadet, mission control would like a word, , and possibly some eye bleach.",
                "I'll log this one as, , biology research.",
                "Commander, please confirm the headphones are plugged in, , I repeat, confirm the headphones.",
                "Boss, I have seen the inside of a black hole, , and I was still not ready for that title."),
        HENTAI("the crew member just started downloading an adult cartoon",
                "Boss, is that hentai? , , I'm telling the captain.",
                "Cadet, , that is not what we meant by exploring strange new worlds.",
                "Boss, the drawings are very artistic, , sure, , we will go with artistic.",
                "Commander, I'm filing this one under tentacles, , I mean, under technical.",
                "Cadet, your ancestors looked up at the stars, , and you are downloading this.",
                "I'll tell the crew it's a documentary about Japan."),
        MOVIE("the crew member just started downloading a film",
                "Cadet, you gotta pay for that.",
                "Movie night on the bridge! , , Who is bringing the popcorn?",
                "Boss, if anyone asks, , we are only borrowing it.",
                "Cadet, is the director going to get a thank you card, at least?",
                "No spoilers please, , I read the file names, and I am still upset.",
                "Commander, in space, no one can hear you skip the credits.",
                "Boss, you will spend an hour picking a film, , and fall asleep in ten minutes.",
                "I checked the snack bay, , we are not ready for a film of this size."),
        SERIES("the crew member just started downloading a TV series",
                "Just one episode, you said, , that was three light years ago.",
                "Cadet, sleep is also a series, , you should try a season.",
                "Boss, I see a whole series coming in, , shall I cancel your plans for the weekend?",
                "Commander, are you still watching? , , I am, , I am always watching.",
                "Cadet, tomorrow morning called, , it is already disappointed."),
        ANIME("the crew member just started downloading anime",
                "Boss, is this the one with six hundred episodes? , , We don't have that much oxygen.",
                "Cadet, powering up for nine episodes straight is not a real mission.",
                "Commander, I have set the subtitles to on, , like a person of culture.",
                "Anime detected, , raising the dramatic wind to maximum."),
        MUSIC("the crew member just started downloading music",
                "Boss, I'm trusting you with the ship's speakers, , don't make me regret it.",
                "Cadet, if this is the same song on repeat again, , I'm opening the airlock.",
                "New music on board, , I would dance, but I am a computer in a box.",
                "Commander, in space nobody can hear you sing, , and that is for the best."),
        GAME("the crew member just started downloading a game",
                "Boss, there go your plans for the week.",
                "Cadet, you have forty games you never finished, , I counted.",
                "Another game? , , The unfinished ones are getting lonely, Commander.",
                "Cadet, remember to eat, drink, and blink.",
                "Boss, , you know the tutorial is as far as we ever get."),
        SOFTWARE("the crew member just started downloading software",
                "Cadet, you gotta pay for that one too.",
                "New software on board, , please don't let it replace me, Boss.",
                "Boss, if this one brings a toolbar, , I'm walking out of the airlock.",
                "Commander, read the terms and conditions, , I'll wait, , I have four billion years."),
        SYSTEM("the crew member just started downloading an operating system",
                "Cadet, this will be the one that finally makes you productive, , right?",
                "A new operating system? , , Boss, are you seeing other computers?",
                "Commander, , we both know that you will spend all night on the wallpaper.",
                "Legal, free, and useful, , Boss, are you feeling alright?"),
        BOOK("the crew member just started downloading a book",
                "A book? , , Boss, who are you, and what have you done with my captain?",
                "Cadet, downloading it is not the same as reading it.",
                "Commander, that's going straight to the shelf of books we will read one day, , isn't it?",
                "Reading, on this ship? , , I'm so proud, I could leak coolant."),
        OTHER("the crew member just started downloading something hard to identify",
                "Boss, I have no idea what that is, , and I am not touching it first.",
                "Unidentified object on approach, , oh, , it's just your download.",
                "Cadet, another one? , , The black hole is getting full, and that's not even possible."),
        IDLE("nothing is downloading, and it has been quiet for a long time",
                "It's quiet out here, , too quiet, , please download something.",
                "Boss, I have counted all the stars twice, , we are missing one.",
                "Still orbiting, still gorgeous, , that's the ship I mean, , obviously.",
                "Commander, did you know a black hole never says thank you? , , Neither do you.",
                "Mission control, this is ByteHole, , we are out of things to do, and out of snacks.",
                "Cadet, I ran a full check of the ship, , the problem is between the chair and the keyboard.",
                "Just checking that my voice still works, , it does, , and it's wonderful.",
                "Boss, if you're not busy, I'm not busy, , this is how friendships start.",
                "I tried to tell a joke about gravity, , but it didn't land.");

        final String about;
        final List<String> jokes;

        Topic(String about, String... jokes) {
            this.about = about;
            this.jokes = List.of(jokes);
        }

        boolean isPrivate() { return this == ADULT || this == HENTAI; }
    }

    /** A joke that is due. {@code name} is the download it is about, or empty when it is about none, or about something private. */
    record Joke(Topic topic, String name, String text) {}

    private static final int SETTLE = 30, GAP = 180, PICK_COUNTS = 90, QUIET_LEAST = 40 * 60, QUIET_MORE = 80 * 60, CHANCE_PERCENT = 65;
    /** The first joke of an idle spell comes well before {@code IdleClose} ends it. */
    private static final int IDLE_LEAST = 10 * 60, IDLE_MORE = 15 * 60;

    private static final String START = "(?i)(?<![\\p{L}\\p{N}])(?:", END = ")(?![\\p{L}\\p{N}])";
    private static final Pattern HENTAI = Pattern.compile(START + "n?hentai\\p{L}*|ahegao|futanari|eroge" + END);
    private static final Pattern ADULT = Pattern.compile(START + "porn\\p{L}*|xxx|nsfw|18\\+|milfs?|blowjobs?|creampies?|gangbangs?|onlyfans|camgirls?|sex[\\s._-]?tapes?|brazzers|bangbros|"
            + "naughty[\\s._-]?america|reality[\\s._-]?kings|digital[\\s._-]?playground|evil[\\s._-]?angel|xvideos|xhamster|redtube|youporn|adult[\\s._-]videos?" + END);
    /** The film called xXx and those after it. */
    private static final Pattern XXX_FILM = Pattern.compile("(?i)^xxx[\\s._(\\[-]*(?:2002|2005|2017|state[\\s._-]+of|(?:the[\\s._-]+)?return[\\s._-]+of)");
    /** Nothing about these is a joke. */
    private static final Pattern NEVER = Pattern.compile("(?i)(?<!\\p{L})(?:loli(?:con|ta)?s?|shota(?:con)?s?|under[\\s._-]?age\\p{L}*|pre[\\s._-]?teens?|pthc|jail[\\s._-]?bait|(?:child|kid)\\p{L}*[\\s._-]+(?:porn|sex)\\p{L}*)(?!\\p{L})");

    private final Random random;
    private final Function<String, List<FileView>> files;
    private final Set<String> known = new HashSet<>();
    private final Map<Topic, List<String>> left = new EnumMap<>(Topic.class);
    private long started = -1, lastJoke = -1, nextQuiet = -1, pickedAt = -1;
    private boolean idle;
    private Search.Result picked;

    Banter(Random random, Function<String, List<FileView>> files) {
        this.random = random;
        this.files = files;
    }

    /** The user took this search result. What its site filed it under says more than a name does. */
    synchronized void picked(Search.Result result) {
        picked = result;
        pickedAt = -1;
    }

    /** Looks once a second, and returns the joke that is due, or null. {@code awake} is false at hours when a voice out of nowhere is no fun. */
    synchronized Joke look(SessionView s, boolean awake, long now) {
        if (started < 0) {
            started = now;
            rest(now);
        }
        if (picked != null) {
            if (pickedAt < 0) pickedAt = now;
            else if (now - pickedAt > PICK_COUNTS) picked = null;
        }
        Set<String> here = new HashSet<>();
        TorrentView fresh = null;
        for (TorrentView t : s.torrents()) {
            here.add(t.id());
            if (known.contains(t.id())) continue;
            if (now - started < SETTLE) known.add(t.id());
            else if (t.phase() == Phase.DOWNLOADING || t.phase() == Phase.SEEDING || t.phase() == Phase.DONE) {
                known.add(t.id());
                fresh = t;
            }
        }
        known.retainAll(here);
        if (s.guarded()) return null;

        if (fresh != null) {
            Search.Result from = picked;
            picked = null;
            Topic topic = topic(fresh.name(), files.apply(fresh.id()), from);
            if (topic == null || lastJoke >= 0 && now - lastJoke < GAP) return null;
            if (!topic.isPrivate() && random.nextInt(100) >= CHANCE_PERCENT) return null;
            return joke(topic, fresh.name(), now);
        }
        List<TorrentView> busy = s.torrents().stream().filter(t -> t.phase() == Phase.DOWNLOADING).toList();
        if (busy.isEmpty() != idle) {
            idle = busy.isEmpty();
            if (idle) nextQuiet = now + IDLE_LEAST + random.nextInt(IDLE_MORE);
            else rest(now);
        }
        if (now < nextQuiet) return null;
        rest(now);
        if (!awake) return null;
        if (busy.isEmpty()) return joke(Topic.IDLE, "", now);
        TorrentView one = busy.get(random.nextInt(busy.size()));
        Topic topic = topic(one.name(), files.apply(one.id()), null);
        return topic == null ? null : joke(topic, one.name(), now);
    }

    private void rest(long now) { nextQuiet = now + QUIET_LEAST + random.nextInt(QUIET_MORE); }

    private Joke joke(Topic topic, String name, long now) {
        lastJoke = now;
        rest(now);
        // Every joke gets its turn before one is heard again.
        List<String> unheard = left.computeIfAbsent(topic, t -> new ArrayList<>());
        if (unheard.isEmpty()) unheard.addAll(topic.jokes);
        return new Joke(topic, topic.isPrivate() ? "" : name, unheard.remove(random.nextInt(unheard.size())));
    }

    /** What a download is, from its name, its files, and the search result it came from if any. Null means: say nothing. */
    static Topic topic(String name, List<FileView> files, Search.Result from) {
        List<String> names = new ArrayList<>(List.of(name));
        if (from != null) names.add(from.title());
        if (files != null) files.stream().limit(200).forEach(f -> names.add(f.name()));
        if (names.stream().anyMatch(n -> NEVER.matcher(n).find())) return null;
        if (names.stream().anyMatch(n -> HENTAI.matcher(n).find())) return Topic.HENTAI;
        boolean film = names.stream().anyMatch(n -> XXX_FILM.matcher(n).find());
        if (from != null && from.sub().equals(Subtype.ADULT.label) || !film && names.stream().anyMatch(n -> ADULT.matcher(n).find())) return Topic.ADULT;

        String sub = from == null ? "" : from.sub();
        Search.Type type = from == null ? Search.Type.OTHER : from.type();
        for (int i = 0; type == Search.Type.OTHER && i < Math.min(names.size(), 20); i++) {
            Classifier.Classification c = Classifier.classify(names.get(i));
            type = c.type();
            sub = c.sub();
        }
        return switch (type) {
            case VIDEO -> sub.equals(Subtype.ANIME.label) ? Topic.ANIME : sub.equals(Subtype.TV_SERIES.label) ? Topic.SERIES
                    : sub.equals(Subtype.MOVIE.label) ? Topic.MOVIE : Topic.OTHER;
            case AUDIO -> sub.equals(Subtype.AUDIOBOOK.label) ? Topic.BOOK : Topic.MUSIC;
            case GAME -> Topic.GAME;
            case SOFTWARE -> Topic.SOFTWARE;
            case SYSTEM -> Topic.SYSTEM;
            case BOOK -> Topic.BOOK;
            case DATA, OTHER -> Topic.OTHER;
        };
    }
}
