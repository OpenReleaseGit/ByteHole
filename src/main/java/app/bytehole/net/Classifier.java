package app.bytehole.net;

import app.bytehole.net.Search.Type;
import java.text.Normalizer;
import java.time.Year;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classifies a search result into a broad {@link Type}, granular {@link Subtype}, and {@link Platform}
 * by fusing structured provider metadata (Torznab/Newznab IDs, Cardigann category paths, tracker forum
 * names, link extensions) with title pattern heuristics.
 */
public final class Classifier {
    public enum Subtype {
        MOVIE("Movie"),
        TV_SERIES("TV series"),
        ANIME("Anime"),
        DOCUMENTARY("Documentary"),
        COURSE("Course"),
        ALBUM("Album"),
        DISCOGRAPHY("Discography"),
        TRACK("Track"),
        LIVE("Live music"),
        AUDIOBOOK("Audiobook"),
        SOUNDTRACK("Soundtrack"),
        PODCAST("Podcast"),
        SAMPLE_PACK("Sample pack"),
        GAME("Game"),
        APP("Software"),
        PLUGIN("Audio plugin"),
        OS("OS"),
        EBOOK("eBook"),
        COMIC("Comic"),
        MANGA("Manga"),
        PAPER("Paper"),
        MAGAZINE("Magazine"),
        DATASET("Dataset"),
        ARCHIVE("Archive"),
        NONE("");

        public final String label;
        Subtype(String label) { this.label = label; }
    }

    public enum Platform {
        WINDOWS("Windows"),
        LINUX("Linux"),
        MACOS("macOS"),
        ANDROID("Android"),
        IOS("iOS"),
        BSD("BSD"),
        SWITCH("Switch"),
        PLAYSTATION("PlayStation"),
        XBOX("Xbox"),
        RETRO("Retro"),
        CROSS_PLATFORM("Multi-OS"),
        NONE("");

        public final String label;
        Platform(String label) { this.label = label; }
    }

    /** All signals a provider can supply about one result. Null/empty fields are ignored. */
    public record Hints(String title, List<Integer> torznabIds, List<String> categories, String link, String sourceId, int year) {
        public Hints {
            title = title == null ? "" : title;
            torznabIds = torznabIds == null ? List.of() : torznabIds;
            categories = categories == null ? List.of() : categories;
            link = link == null ? "" : link;
            sourceId = sourceId == null ? "" : sourceId;
        }
    }

    /**
     * {@code label} is the concise subtitle tag (e.g. {@code "Linux OS"}, {@code "PC game"}, {@code "TV series"}).
     * {@code sub} is the secondary filter pill label under {@code type} (e.g. {@code "Linux"}, {@code "PC"}, {@code "TV series"}).
     */
    public record Classification(Type type, Subtype subtype, Platform platform, String label, String sub, int year) {}

    // ---- Year extraction ----
    private static final Pattern PAREN_YEAR = Pattern.compile("[(\\[\\{]((?:19|20)\\d{2})[)\\]\\}]");
    private static final Pattern BARE_YEAR = Pattern.compile("(?<![\\d\\p{L}])((?:19|20)\\d{2})(?![\\d\\p{L}])");
    private static final Pattern RESOLUTION_OR_DIM = Pattern.compile("(?i)\\b(?:1920|2048)\\s*[x×]\\s*\\d{3,4}|\\b(?:1920|2048)\\s*(?:mb|gb|kb|kbps|hz|px)\\b");

    // ---- File extension hints (URL path or title suffix) ----
    private static final Pattern EXT_OS_IMAGE = Pattern.compile("(?i)\\.(iso|img|raw|qcow2|vmdk|vhd|vhdx)(?:\\.(?:xz|gz|zst|bz2))?(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_WIN = Pattern.compile("(?i)\\.(exe|msi|msix|appx)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_MAC = Pattern.compile("(?i)\\.(dmg|pkg)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_LINUX = Pattern.compile("(?i)\\.(deb|rpm|appimage|flatpak|snap)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_ANDROID = Pattern.compile("(?i)\\.(apk|xapk|apkm)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_IOS = Pattern.compile("(?i)\\.ipa(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_SWITCH = Pattern.compile("(?i)\\.(nsp|xci|nsz)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_RETRO = Pattern.compile("(?i)\\.(cia|3ds|nds|gba|gbc|nes|sfc|smc|n64|z64|chd|rvz|wbfs|vpk)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_AUDIOBOOK = Pattern.compile("(?i)\\.m4b(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_COMIC = Pattern.compile("(?i)\\.(cbz|cbr|cb7)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_EBOOK = Pattern.compile("(?i)\\.(epub|mobi|azw3?|fb2|djvu|pdf)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_AUDIO = Pattern.compile("(?i)\\.(flac|mp3|alac|ape|opus|aac|ogg|wav|dsf|m4a)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");
    private static final Pattern EXT_VIDEO = Pattern.compile("(?i)\\.(mkv|mp4|avi|m2ts|ts|webm|mov|m4v)(?:\\.torrent)?(?:$|[?&#\\s\\)\\]])");

    // ---- Title patterns ----
    private static final Pattern TV_EPISODE = Pattern.compile("(?i)(?<![\\p{L}\\d])(?:s\\d{1,2}e\\d{1,3}(?:-?e?\\d{1,3})?|s\\d{1,2}(?:\\s*[-–]\\s*s?\\d{1,2})?(?![\\p{L}\\d])|\\d{1,2}x\\d{2}(?!\\d)|season\\s*\\d{1,2}|complete\\s+series|miniseries|mini-series|episodes?\\s*\\d+|ep\\.?\\s*\\d{1,3}|20\\d{2}\\.\\d{2}\\.\\d{2})");
    private static final Pattern TV_SOURCE = Pattern.compile("(?i)\\b(hdtv|pdtv|dsr|tvrip|webisode)\\b");
    private static final Pattern ANIME_FANSUB = Pattern.compile("^\\[[^\\]]{2,30}\\]\\s*.+(?:-\\s*\\d{1,3}\\b|\\[(?:720p|1080p|2160p|480p|bd|hevc|10-?bit|dual[\\s._-]?audio|h\\.?26[45]|av1)[^\\]]*\\])", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANIME_CUE = Pattern.compile("(?i)\\b(anime|ova|ona|bdmv|dual[\\s._-]?audio|multi[\\s._-]?sub|subsplease|horriblesubs|erai-raws|judas|ember|nyaa|subbed|аниме)\\b");
    private static final Pattern DOCUMENTARY_CUE = Pattern.compile("(?i)\\b(documentary|docuseries|national[\\s._-]+geographic|natgeo|bbc[\\s._-]+earth|frontline|nova[\\s._-]+pbs|документальн)\\b");
    private static final Pattern COURSE_CUE = Pattern.compile("(?i)\\b(udemy|coursera|pluralsight|masterclass|lynda|bootcamp|video\\s+course|lecture\\s+series|lectures|tutorial\\s+series|видеоурок|обучающ)\\b");
    private static final Pattern VIDEO_SPEC = Pattern.compile("(?i)(?<![\\p{L}\\d])(2160p|1080[pi]|720p|576p|480p|4k[\\s._-]?uhd|uhd|blu-?ray|bdrip|brrip|bdremux|remux|web-?dl|webrip|dvdrip|dvd-?r|hdrip|hdcam|tsrip|camrip|x26[45]|h\\.?26[45]|hevc|av1|xvid|divx|dts-?hd|truehd|atmos|hdr10\\+?|dolby[\\s._-]vision|imax|directors?[\\s._-]cut|extended[\\s._-]cut|mkv|mp4)(?![\\p{L}\\d])");

    private static final Pattern AUDIOBOOK_CUE = Pattern.compile("(?i)\\b(audiobook|audio[\\s._-]book|unabridged|abridged|m4b|librivox|audible|narrated\\s+by|read\\s+by|аудиокниг)\\b");
    private static final Pattern PODCAST_CUE = Pattern.compile("(?i)\\b(podcast|подкаст)\\b");
    private static final Pattern DISCOGRAPHY_CUE = Pattern.compile("(?i)\\b(discography|complete\\s+albums|studio\\s+albums|box[\\s._-]?set|anthology|complete\\s+works|дискографи)\\b");
    private static final Pattern SOUNDTRACK_CUE = Pattern.compile("(?i)\\b(ost|o\\.s\\.t\\.|soundtrack|original\\s+score|original\\s+motion\\s+picture|original\\s+game\\s+soundtrack|саундтрек)\\b");
    private static final Pattern LIVE_MUSIC_CUE = Pattern.compile("(?i)\\b(live\\s+at|live\\s+in|concert\\s+recording|bootleg|sbd|etree|\\d{4}-\\d{2}-\\d{2}\\s+live)\\b");
    private static final Pattern AUDIO_SPEC = Pattern.compile("(?i)(?<![\\p{L}\\d])(flac|mp3|320\\s?kbps|256\\s?kbps|192\\s?kbps|v0|v2|alac|ape|opus|ogg|aac|wav|dsd|dsf|24[\\s._-]?bit|16[\\s._-]?bit|96\\s?khz|44\\.1\\s?khz|cdrip|vinyl[\\s._-]?rip|web[\\s._-]flac|lossless|hi-?res)(?![\\p{L}\\d])");

    private static final Pattern GAME_STRONG = Pattern.compile("(?i)\\b(fitgirl|dodi|elamigos|codex|skidrow|plaza|rune|tenoke|empress|razor1911|kaos\\s*repack|xatab|steamrip|goldberg|gog[\\s._-]games?|\\[gog\\]|\\(gog\\)|pc[\\s._-]game|repack\\s+by|fitgirl\\s+repack|dodi\\s+repack|goty|game\\s+of\\s+the\\s+year|build\\s+\\d{6,})\\b");
    private static final Pattern GAME_CONSOLE_SWITCH = Pattern.compile("(?i)(?:\\bnintendo[\\s._-]?switch\\b|\\[(?:switch|nsp|xci|nsz)\\]|\\b(?:nsp|xci|nsz)\\b)");
    private static final Pattern GAME_CONSOLE_PS = Pattern.compile("(?i)(?:\\b(?:playstation|ps[1-5]|psx|psp|ps[\\s._-]?vita)\\b|\\b(?:cusa|ppsa)\\d{5}\\b)");
    private static final Pattern GAME_CONSOLE_XBOX = Pattern.compile("(?i)\\b(xbox(?:\\s*(?:360|one|series\\s*[xs]?))?|x360|xb1|xsx)\\b");
    private static final Pattern GAME_CONSOLE_RETRO = Pattern.compile("(?i)\\b(snes|super\\s+nintendo|n64|gamecube|wiiu?|game\\s*boy|gba|gbc|nds|3ds|dreamcast|sega\\s+genesis|megadrive|mame|romset|no-intro|redump|dosbox|ms-?dos|scummvm)\\b");
    private static final Pattern GAME_REPACK = Pattern.compile("(?i)\\b(repack|gog|dlc|all\\s+dlcs?|multi\\d{1,2}|steam|crackfix|definitive\\s+edition|ultimate\\s+edition|deluxe\\s+edition|complete\\s+edition)\\b");

    private static final Pattern LINUX_DISTRO = Pattern.compile("(?i)\\b(ubuntu|kubuntu|xubuntu|lubuntu|edubuntu|debian|fedora|arch[\\s._-]?linux|manjaro|linux[\\s._-]?mint|mint\\s+\\d{2}|opensuse|suse|centos|rocky[\\s._-]?linux|almalinux|kali[\\s._-]?linux|tails|pop!?_?os|elementary[\\s._-]?os|zorin[\\s._-]?os|endeavouros|nixos|alpine[\\s._-]?linux|gentoo|slackware|proxmox|truenas|opnsense|pfsense|raspberry[\\s._-]?pi[\\s._-]?os|armbian|garuda[\\s._-]?linux|cachyos|bazzite|nobara|mx[\\s._-]?linux|void[\\s._-]?linux|solus|antix)\\b");
    private static final Pattern BSD_DISTRO = Pattern.compile("(?i)\\b(freebsd|openbsd|netbsd|dragonflybsd|ghostbsd)\\b");
    private static final Pattern OS_IMAGE_CUE = Pattern.compile("(?i)\\b(iso|live|desktop|server|netinst|workstation|dvd|cloudimg|minimal|xfce|kde|gnome|cinnamon|mate|amd64|arm64|x86_64|aarch64|bootable|install(?:er)?\\s+image)\\b");
    private static final Pattern WIN_OS_SUBJECT = Pattern.compile("(?i)^(?:microsoft\\s+)?windows\\s*(?:11|10|8\\.1|8|7|xp|server\\s*20\\d\\d|ltsc|iot)\\b");
    private static final Pattern WIN_OS_EDITION = Pattern.compile("(?i)\\b(iso|msdn|rtm|esd|aio|ltsc|2[0-6]h[12]|pro|enterprise|home|education|en-us|ru-ru|multilingual|x64|x86)\\b");
    private static final Pattern MAC_OS_SUBJECT = Pattern.compile("(?i)(?:^install\\s+macos|^macos\\s+(?:tahoe|sequoia|sonoma|ventura|monterey|big\\s+sur|catalina|mojave|high\\s+sierra))\\b");

    private static final Pattern SEMVER = Pattern.compile("(?i)(?<![\\p{L}\\d])v?\\d+\\.\\d+(?:\\.\\d+){0,2}(?![\\p{L}\\d])");
    private static final Pattern AUDIO_PLUGIN_CUE = Pattern.compile("(?i)(?<![\\p{L}\\d])(vsti?|vst3|aax|rtas|clap|lv2|au(?=[\\s,/|+\\]\\)]+(?:vst|vsti|vst3|aax|rtas|clap|standalone|mac|macos|win|windows|x64))|standalone(?=[\\s,/|]+(?:vst|vsti|vst3|aax|au|clap))|kontakt(?![\\s._-]*librar)|synthesizer|virtual[\\s._-]instrument|audio[\\s._-]plugin|daw|ce-v\\.r|team[\\s._-]r2r)(?![\\p{L}\\d])");
    private static final Pattern SAMPLE_PACK_CUE = Pattern.compile("(?i)(?:(?<![\\p{L}\\d])(soundbanks?|soundsets?|sound[\\s._-]?librar(?:y|ies)|presets?|preset[\\s._-]?packs?|sample[\\s._-]?packs?|sample[\\s._-]?librar(?:y|ies)|(?:drum|vocal|audio|synth|wav)[\\s._-]?samples?|drum[\\s._-]?kits?|loop[\\s._-]?kits?|midi[\\s._-]?(?:packs?|kits?)|one[\\s._-]?shot[\\s._-]?kits?|construction[\\s._-]?kits?|wavetables?|kontakt[\\s._-]?librar(?:y|ies)|impulse[\\s._-]?responses?|one[\\s._-]?shots?|sound[\\s._-]?effects?|sfx[\\s._-]?packs?|loops?[\\s._-]?packs?|vocal[\\s._-]?chops?|splice[\\s._-]+sounds|factory[\\s._-]+(?:content|library|bank)|fxp|fxb|nki|nks|sf2|sfz|fst|refx[\\s._-]+nexus|vengeance[\\s._-]+(?:sound|essential|electro|clubsounds)|nexus[\\s._-]?\\d*[\\s._-]+(?:expansion|exp|content|library|factory))(?![\\p{L}\\d])|[(\\[](?:wav|aiff?|rex|rx2)[\\s,/]+(?:aiff?|fst|midi|rex|rx2|nki|flp|wav)[)\\]]|\\bexp\\s*[-–:]\\s*\\p{L}|\\bexpansion[\\s._-]*(?:pack\\b)?[^\\n]{0,40}\\b(?:nexus|serum|massive|sylenth|spire|omnisphere|kontakt|synth|presets?|soundbank|wav|midi|refx|vengeance)\\b|\\b(?:nexus|serum|massive|sylenth|spire|omnisphere|kontakt|synth|refx|vengeance)\\b[^\\n]{0,40}\\bexpansions?\\b)");
    private static final Pattern SOFTWARE_REPACK = Pattern.compile("(?i)\\brepack\\s+by\\s+(?:kpojiuk|m0nkrus|chovka|tryroo?m|diakov|lrepacks|elchupacabra)\\b");
    private static final Pattern SOFTWARE_CUE = Pattern.compile("(?i)(?<![\\p{L}\\d])(portable|pre-?activated|multilingual|installer|setup|keygen|patch|cracked|crack|activated|appimage|flatpak|snap|deb|rpm|msi|exe|dmg|pkg|apk|xapk|x86_64|x64|x86|win64|win32|apple\\s+silicon|universal2|sdk|ide|plugin|vst3?|vsti|aax|driver|firmware|utility|software)(?![\\p{L}\\d])");

    private static final Pattern PLAT_WIN = Pattern.compile("(?i)(?<![\\p{L}\\d])(windows|win64|win32|win\\s*x64|win1[01]|x86_64-win|win/mac|win\\b)(?![\\p{L}\\d])");
    private static final Pattern PLAT_MAC = Pattern.compile("(?i)(?<![\\p{L}\\d])(macos|mac\\s*os|osx|os\\s*x|apple\\s+silicon|universal2|mac\\b)(?![\\p{L}\\d])");
    private static final Pattern PLAT_LINUX = Pattern.compile("(?i)(?<![\\p{L}\\d])(linux|gnu/linux|appimage|flatpak|snap|ubuntu|debian|fedora|arch)(?![\\p{L}\\d])");
    private static final Pattern PLAT_ANDROID = Pattern.compile("(?i)(?<![\\p{L}\\d])(android|apk|xapk|apkm|arm64-v8a|armeabi)(?![\\p{L}\\d])");
    private static final Pattern PLAT_IOS = Pattern.compile("(?i)(?<![\\p{L}\\d])(ios|ipad|iphone|ipa)(?![\\p{L}\\d])");
    private static final Pattern PLAT_BSD = Pattern.compile("(?i)(?<![\\p{L}\\d])(freebsd|openbsd|netbsd|bsd)(?![\\p{L}\\d])");

    private static final Pattern BOOK_MANGA = Pattern.compile("(?i)\\b(manga|tankobon|манга|viz\\s+media|kodansha|yen\\s+press|shonen\\s+jump)\\b");
    private static final Pattern BOOK_COMIC = Pattern.compile("(?i)(?:\\b(cbz|cbr|cb7|comics?|graphic\\s+novel|комикс|marvel|dc\\s+comics|image\\s+comics|dark\\s+horse)\\b|#\\d{1,3}\\s*\\((?:19|20)\\d{2}\\))");
    private static final Pattern BOOK_MAGAZINE = Pattern.compile("(?i)\\b(magazine|true\\s*pdf|issue\\s*#?\\d+|журнал)\\b");
    private static final Pattern BOOK_PAPER = Pattern.compile("(?i)\\b(arxiv|proceedings|ieee|acm\\s+sig|thesis|dissertation|whitepaper|preprint|research\\s+paper)\\b");
    private static final Pattern BOOK_EBOOK = Pattern.compile("(?i)(?<![\\p{L}\\d])(epub|mobi|azw3?|fb2|djvu|pdf|e-?book|retail\\s+epub|o'?reilly|manning|packt|apress|springer|wiley|for\\s+dummies|\\d+(?:st|nd|rd|th)\\s+edition)(?![\\p{L}\\d])");

    private static final Pattern DATA_CUE = Pattern.compile("(?i)\\b(dataset|corpus|benchmark|wikipedia|openstreetmap|planet\\s+\\d{4}|model\\s+weights|checkpoint|gguf|safetensors|parquet|geojson|sql\\s+dump|csv\\s+dump|data\\s+dump)\\b");

    private Classifier() {}

    public static Classification classify(String title) {
        return classify(new Hints(title, List.of(), List.of(), "", "", 0));
    }

    public static Classification classify(Hints hints) {
        String title = hints.title().strip();
        int year = hints.year() > 0 ? hints.year() : extractYear(title);

        // Stage 1: structured provider metadata (Torznab IDs, Cardigann/tracker categories, source priors)
        Meta meta = parseMetadata(hints);

        // Stage 2: URL/filename extensions + title heuristics
        ExtHint ext = parseExtension(hints.link(), title);
        TitleSignal sig = parseTitle(title);

        // Stage 3: conflict resolution & refinement
        Type type;
        Subtype subtype = Subtype.NONE;
        Platform platform = Platform.NONE;

        if (meta.locked && meta.type != Type.OTHER) {
            type = meta.type;
            subtype = meta.subtype;
            platform = meta.platform;

            // Unmistakable format overrides even on locked categories (e.g., .m4b under Books, FLAC OST under Games)
            if (ext.subtype == Subtype.AUDIOBOOK || (type == Type.BOOK && sig.audiobook)) {
                type = Type.AUDIO;
                subtype = Subtype.AUDIOBOOK;
                platform = Platform.NONE;
            } else if ((type == Type.GAME || type == Type.VIDEO) && sig.soundtrack && (sig.audioSpec || ext.type == Type.AUDIO)) {
                type = Type.AUDIO;
                subtype = Subtype.SOUNDTRACK;
                platform = Platform.NONE;
            } else {
                // Refine subtype & platform within the locked broad type
                subtype = refineSubtype(type, subtype, sig, ext);
                platform = refinePlatform(type, platform, title, ext, hints.sourceId());
            }
        } else if (meta.type != Type.OTHER) {
            // Coarse provider prior (e.g. generic PC, Internet Archive mediatype, FOSS Torrents, Torznab 4000/4020)
            type = meta.type;
            subtype = meta.subtype;
            platform = meta.platform;

            if (type == Type.SOFTWARE || type == Type.SYSTEM) {
                // Specialize coarse PC/software into GAME, SYSTEM, or SOFTWARE
                if (sig.audiobook || ext.subtype == Subtype.AUDIOBOOK) {
                    type = Type.AUDIO; subtype = Subtype.AUDIOBOOK; platform = Platform.NONE;
                } else if (sig.soundtrack && (sig.audioSpec || ext.type == Type.AUDIO)) {
                    type = Type.AUDIO; subtype = Subtype.SOUNDTRACK; platform = Platform.NONE;
                } else if (isBookArtifact(sig, ext)) {
                    type = Type.BOOK; subtype = pickBookSubtype(sig, ext); platform = Platform.NONE;
                } else if (sig.console != Platform.NONE || ext.console != Platform.NONE || sig.strongGame) {
                    type = Type.GAME; subtype = Subtype.GAME;
                    platform = firstNonNone(ext.console, sig.console, platform, detectSoftwarePlatform(title, ext), Platform.WINDOWS);
                } else if (sig.audioPlugin) {
                    type = Type.SOFTWARE; subtype = Subtype.PLUGIN;
                    platform = refinePlatform(Type.SOFTWARE, platform, title, ext, hints.sourceId());
                } else if (sig.samplePack) {
                    type = Type.AUDIO; subtype = Subtype.SAMPLE_PACK; platform = Platform.NONE;
                } else if (isOsRelease(title, ext, hints.sourceId())) {
                    type = Type.SYSTEM; subtype = Subtype.OS;
                    platform = refinePlatform(Type.SYSTEM, platform, title, ext, hints.sourceId());
                } else if (type == Type.SYSTEM && ext.osImage) {
                    subtype = Subtype.OS;
                    platform = refinePlatform(Type.SYSTEM, platform, title, ext, hints.sourceId());
                } else if (type == Type.SYSTEM && meta.pcIso && !isOsRelease(title, ext, hints.sourceId())) {
                    // Torznab 4020 PC/ISO without distro/OS cues is usually a Windows software ISO
                    type = Type.SOFTWARE; subtype = Subtype.APP;
                    platform = refinePlatform(Type.SOFTWARE, platform, title, ext, hints.sourceId());
                } else {
                    subtype = type == Type.SYSTEM ? Subtype.OS : Subtype.APP;
                    platform = refinePlatform(type, platform, title, ext, hints.sourceId());
                }
            } else {
                // Coarse VIDEO / AUDIO / BOOK / DATA / GAME
                if (type == Type.BOOK && (sig.audiobook || ext.subtype == Subtype.AUDIOBOOK)) {
                    type = Type.AUDIO; subtype = Subtype.AUDIOBOOK;
                } else if ((type == Type.GAME || type == Type.VIDEO) && sig.soundtrack && (sig.audioSpec || ext.type == Type.AUDIO)) {
                    type = Type.AUDIO; subtype = Subtype.SOUNDTRACK; platform = Platform.NONE;
                } else {
                    subtype = refineSubtype(type, subtype, sig, ext);
                    platform = refinePlatform(type, platform, title, ext, hints.sourceId());
                }
            }
        } else {
            // No provider metadata: pure extension + title heuristic priority order
            if (sig.audiobook || ext.subtype == Subtype.AUDIOBOOK) {
                type = Type.AUDIO; subtype = Subtype.AUDIOBOOK;
            } else if (isBookArtifact(sig, ext)) {
                type = Type.BOOK; subtype = pickBookSubtype(sig, ext);
            } else if (sig.soundtrack && (sig.audioSpec || ext.type == Type.AUDIO || !sig.videoSpec)) {
                type = Type.AUDIO; subtype = Subtype.SOUNDTRACK;
            } else if (sig.anime && (sig.videoSpec || ext.type == Type.VIDEO || sig.fansub || sig.tvEpisode)) {
                type = Type.VIDEO; subtype = Subtype.ANIME;
            } else if (sig.tvEpisode || (sig.tvSource && sig.videoSpec)) {
                type = Type.VIDEO; subtype = Subtype.TV_SERIES;
            } else if (sig.course && (sig.videoSpec || ext.type == Type.VIDEO)) {
                type = Type.VIDEO; subtype = Subtype.COURSE;
            } else if (sig.videoSpec || ext.type == Type.VIDEO) {
                type = Type.VIDEO;
                subtype = sig.documentary ? Subtype.DOCUMENTARY : Subtype.MOVIE;
            } else if (ext.console != Platform.NONE || sig.console != Platform.NONE || sig.strongGame) {
                type = Type.GAME; subtype = Subtype.GAME;
                platform = firstNonNone(ext.console, sig.console, detectSoftwarePlatform(title, ext), Platform.WINDOWS);
            } else if (sig.audioPlugin) {
                type = Type.SOFTWARE; subtype = Subtype.PLUGIN;
                platform = refinePlatform(Type.SOFTWARE, ext.softwarePlatform, title, ext, hints.sourceId());
            } else if (sig.samplePack) {
                type = Type.AUDIO; subtype = Subtype.SAMPLE_PACK;
            } else if (isOsRelease(title, ext, hints.sourceId())) {
                type = Type.SYSTEM; subtype = Subtype.OS;
                platform = refinePlatform(Type.SYSTEM, Platform.NONE, title, ext, hints.sourceId());
            } else if (ext.softwarePlatform != Platform.NONE || (sig.softwareCue && !sig.audioSpec)) {
                type = Type.SOFTWARE; subtype = Subtype.APP;
                platform = refinePlatform(Type.SOFTWARE, ext.softwarePlatform, title, ext, hints.sourceId());
            } else if (sig.discography) {
                type = Type.AUDIO; subtype = Subtype.DISCOGRAPHY;
            } else if (sig.podcast) {
                type = Type.AUDIO; subtype = Subtype.PODCAST;
            } else if (sig.liveMusic && (sig.audioSpec || ext.type == Type.AUDIO)) {
                type = Type.AUDIO; subtype = Subtype.LIVE;
            } else if (sig.audioSpec || ext.type == Type.AUDIO) {
                type = Type.AUDIO; subtype = sig.liveMusic ? Subtype.LIVE : Subtype.ALBUM;
            } else if (sig.dataCue) {
                type = Type.DATA; subtype = title.toLowerCase(Locale.ROOT).contains("dump") ? Subtype.ARCHIVE : Subtype.DATASET;
            } else if (sig.semver && detectSoftwarePlatform(title, ext) != Platform.NONE) {
                type = Type.SOFTWARE; subtype = Subtype.APP;
                platform = detectSoftwarePlatform(title, ext);
            } else if (sig.gameRepack && detectSoftwarePlatform(title, ext) != Platform.NONE) {
                type = Type.GAME; subtype = Subtype.GAME;
                platform = detectSoftwarePlatform(title, ext);
            } else if (sig.course) {
                type = Type.VIDEO; subtype = Subtype.COURSE;
            } else if (sig.documentary) {
                type = Type.VIDEO; subtype = Subtype.DOCUMENTARY;
            } else if (sig.anime) {
                type = Type.VIDEO; subtype = Subtype.ANIME;
            } else {
                type = Type.OTHER;
            }
        }

        // Stage 4: the title rule library fills in what the stages above left open, and never argues with a provider.
        TitleRules.Facts rules = TitleRules.read(title);
        boolean open = meta.type == Type.OTHER;
        if (rules.type() != null && (type == Type.OTHER || (open && rules.strong() && narrows(type, subtype, rules.type(), title)))) {
            type = rules.type();
            subtype = rules.subtype() != Subtype.NONE ? rules.subtype() : plain(type);
            platform = Platform.NONE;
        } else if (rules.type() == type || rules.type() == null) {
            if (rules.subtype() == Subtype.PLUGIN && type == Type.SOFTWARE && subtype != Subtype.PLUGIN && (open || subtype == Subtype.APP)) {
                subtype = Subtype.PLUGIN;
            } else if (subtype == Subtype.NONE && rules.subtype() != Subtype.NONE && fits(type, rules.subtype())) {
                subtype = rules.subtype();
            }
        }
        if ((type == Type.SOFTWARE || type == Type.SYSTEM || type == Type.GAME) && platform == Platform.NONE && !rules.guessed() && !rules.platforms().isEmpty()) {
            platform = rules.platforms().size() == 1 ? rules.platforms().iterator().next()
                    : rules.platforms().stream().allMatch(Classifier::desktop) ? Platform.CROSS_PLATFORM : rules.platforms().iterator().next();
        }

        // Strict guardrail: never attach OS/console platforms outside SOFTWARE, SYSTEM, GAME
        if (type != Type.SOFTWARE && type != Type.SYSTEM && type != Type.GAME) {
            platform = Platform.NONE;
        }

        String label = formatLabel(type, subtype, platform);
        String sub = formatSub(type, subtype, platform);
        return new Classification(type, subtype, platform, label, sub, year);
    }

    /**
     * Where a settled rule may overrule a guess made from the title: plain software that is really a game, a system or
     * a pack of assets; a "PDF" or a console name inside the name of a program; an album guessed from "2.0"; and a
     * disc image of a system whatever else its file name looks like.
     */
    private static boolean narrows(Type type, Subtype subtype, Type to, String title) {
        if (type == to) return false;
        if (to == Type.SYSTEM && DISC_IMAGE.matcher(title).find()) return true;
        boolean runs = to == Type.GAME || to == Type.SOFTWARE || to == Type.SYSTEM;
        return switch (type) {
            case SOFTWARE -> subtype == Subtype.APP && (to == Type.GAME || to == Type.SYSTEM || to == Type.DATA);
            case BOOK -> subtype == Subtype.EBOOK && to == Type.SOFTWARE;
            case GAME -> to == Type.SOFTWARE;
            case AUDIO -> subtype == Subtype.ALBUM && runs;
            default -> false;
        };
    }

    private static final Pattern DISC_IMAGE = Pattern.compile("(?i)\\.(iso|img)$");

    private static boolean desktop(Platform p) {
        return p == Platform.WINDOWS || p == Platform.MACOS || p == Platform.LINUX || p == Platform.BSD;
    }

    private static Subtype plain(Type type) {
        return switch (type) {
            case VIDEO -> Subtype.MOVIE;
            case AUDIO -> Subtype.ALBUM;
            case GAME -> Subtype.GAME;
            case SOFTWARE -> Subtype.APP;
            case SYSTEM -> Subtype.OS;
            case BOOK -> Subtype.EBOOK;
            case DATA -> Subtype.DATASET;
            case OTHER -> Subtype.NONE;
        };
    }

    private static boolean fits(Type type, Subtype subtype) {
        return switch (subtype) {
            case MOVIE, TV_SERIES, ANIME, DOCUMENTARY, COURSE -> type == Type.VIDEO;
            case ALBUM, DISCOGRAPHY, TRACK, LIVE, AUDIOBOOK, SOUNDTRACK, PODCAST, SAMPLE_PACK -> type == Type.AUDIO;
            case GAME -> type == Type.GAME;
            case APP, PLUGIN -> type == Type.SOFTWARE;
            case OS -> type == Type.SYSTEM;
            case EBOOK, COMIC, MANGA, PAPER, MAGAZINE -> type == Type.BOOK;
            case DATASET, ARCHIVE -> type == Type.DATA;
            case NONE -> false;
        };
    }

    /** Whether external metadata artwork lookup makes sense for this result (avoids OS ISOs, datasets, software, sample packs). */
    public static boolean externalLookupEligible(Search.Result r) {
        if (r == null || r.title().isBlank()) return false;
        return switch (r.type()) {
            case VIDEO -> !Subtype.COURSE.label.equals(r.sub());
            case AUDIO -> !Subtype.SAMPLE_PACK.label.equals(r.sub());
            case GAME -> true;
            case BOOK -> !Subtype.PAPER.label.equals(r.sub()) && !Subtype.MAGAZINE.label.equals(r.sub());
            default -> false;
        };
    }

    /** Extracts a plausible release year (1920..currentYear+1) from a title, avoiding resolutions and byte sizes. */
    public static int extractYear(String text) {
        if (text == null || text.isBlank()) return 0;
        String cleaned = RESOLUTION_OR_DIM.matcher(text).replaceAll(" ");
        int maxYear = Year.now().getValue() + 1;

        // Prefer parenthesized/bracketed year such as "(2024)" or "[1999]"
        int found = 0;
        Matcher paren = PAREN_YEAR.matcher(cleaned);
        while (paren.find()) {
            int y = Integer.parseInt(paren.group(1));
            if (y >= 1920 && y <= maxYear) found = y;
        }
        if (found > 0) return found;

        // Otherwise inspect bare 4-digit years, skipping a bare year at index 0 (e.g. "2001 A Space Odyssey")
        Matcher bare = BARE_YEAR.matcher(cleaned);
        while (bare.find()) {
            if (bare.start() == 0) continue;
            int y = Integer.parseInt(bare.group(1));
            if (y >= 1920 && y <= maxYear) return y;
        }
        return 0;
    }

    // ---- Stage 1: Metadata Parsing ----

    private record Meta(Type type, Subtype subtype, Platform platform, boolean locked, boolean pcIso) {
        static final Meta EMPTY = new Meta(Type.OTHER, Subtype.NONE, Platform.NONE, false, false);
    }

    private static Meta parseMetadata(Hints hints) {
        // 1. Torznab/Newznab numeric category IDs (prefer the most specific subcategory if several are listed)
        Meta fromId = Meta.EMPTY;
        for (int id : hints.torznabIds()) {
            Meta m = fromTorznab(id);
            if (m.type != Type.OTHER && (fromId.type == Type.OTHER || (id % 1000 != 0 && fromId.subtype == Subtype.NONE && fromId.platform == Platform.NONE))) {
                fromId = m;
            }
        }
        if (fromId.type != Type.OTHER) return fromId;

        // 2. Category paths / names (Cardigann Top/Sub, Prowlarr names, RuTracker forums, IA mediatype + collection)
        Meta fromCat = Meta.EMPTY;
        for (String raw : hints.categories()) {
            if (raw == null || raw.isBlank()) continue;
            Meta m = fromCategoryText(raw.strip());
            if (m.type != Type.OTHER) {
                if (fromCat.type == Type.OTHER || specificity(m) > specificity(fromCat)) fromCat = m;
            }
        }
        if (fromCat.type != Type.OTHER) return fromCat;

        // 3. Source-level priors for bundled/known providers
        return switch (hints.sourceId().toLowerCase(Locale.ROOT)) {
            case "ubuntu" -> new Meta(Type.SYSTEM, Subtype.OS, Platform.LINUX, true, false);
            case "openfilms" -> new Meta(Type.VIDEO, Subtype.MOVIE, Platform.NONE, true, false);
            default -> Meta.EMPTY;
        };
    }

    private static int specificity(Meta m) {
        int score = m.type == Type.OTHER ? 0 : 1;
        if (m.locked) score += 2;
        if (m.subtype != Subtype.NONE) score += 2;
        if (m.platform != Platform.NONE) score += 2;
        return score;
    }

    private static Meta fromTorznab(int id) {
        if (id >= 1000 && id < 2000) {
            Platform p = switch (id) {
                case 1010, 1030, 1110, 1120, 1130 -> Platform.SWITCH;
                case 1020, 1080, 1180 -> Platform.PLAYSTATION;
                case 1040, 1050, 1140 -> Platform.XBOX;
                case 1060, 1070, 1090 -> Platform.RETRO;
                default -> Platform.NONE;
            };
            return new Meta(Type.GAME, Subtype.GAME, p, true, false);
        }
        if (id >= 2000 && id < 3000) return new Meta(Type.VIDEO, Subtype.MOVIE, Platform.NONE, true, false);
        if (id >= 3000 && id < 4000) {
            return switch (id) {
                case 3020 -> new Meta(Type.VIDEO, Subtype.NONE, Platform.NONE, true, false);
                case 3030 -> new Meta(Type.AUDIO, Subtype.AUDIOBOOK, Platform.NONE, true, false);
                case 3050 -> new Meta(Type.AUDIO, Subtype.PODCAST, Platform.NONE, true, false);
                default -> new Meta(Type.AUDIO, Subtype.NONE, Platform.NONE, true, false);
            };
        }
        if (id >= 4000 && id < 5000) {
            return switch (id) {
                case 4010 -> new Meta(Type.SOFTWARE, Subtype.APP, Platform.WINDOWS, false, false);
                case 4020 -> new Meta(Type.SYSTEM, Subtype.OS, Platform.NONE, false, true);
                case 4030 -> new Meta(Type.SOFTWARE, Subtype.APP, Platform.MACOS, true, false);
                case 4050 -> new Meta(Type.GAME, Subtype.GAME, Platform.WINDOWS, true, false);
                case 4060 -> new Meta(Type.SOFTWARE, Subtype.APP, Platform.IOS, true, false);
                case 4070 -> new Meta(Type.SOFTWARE, Subtype.APP, Platform.ANDROID, true, false);
                default -> new Meta(Type.SOFTWARE, Subtype.NONE, Platform.NONE, false, false);
            };
        }
        if (id >= 5000 && id < 6000) {
            return switch (id) {
                case 5070 -> new Meta(Type.VIDEO, Subtype.ANIME, Platform.NONE, true, false);
                case 5080 -> new Meta(Type.VIDEO, Subtype.DOCUMENTARY, Platform.NONE, true, false);
                default -> new Meta(Type.VIDEO, Subtype.TV_SERIES, Platform.NONE, true, false);
            };
        }
        if (id >= 6000 && id < 7000) return new Meta(Type.VIDEO, Subtype.NONE, Platform.NONE, true, false);
        if (id >= 7000 && id < 8000) {
            return switch (id) {
                case 7010 -> new Meta(Type.BOOK, Subtype.MAGAZINE, Platform.NONE, true, false);
                case 7020 -> new Meta(Type.BOOK, Subtype.EBOOK, Platform.NONE, true, false);
                case 7030 -> new Meta(Type.BOOK, Subtype.COMIC, Platform.NONE, true, false);
                default -> new Meta(Type.BOOK, Subtype.NONE, Platform.NONE, true, false);
            };
        }
        return Meta.EMPTY;
    }

    private static Meta fromCategoryText(String raw) {
        // Numeric category string passed in categories list
        if (raw.matches("\\d{4}")) return fromTorznab(Integer.parseInt(raw));

        String lower = raw.toLowerCase(Locale.ROOT).strip();

        // Cardigann standard Top/Sub paths
        if (lower.startsWith("movies")) return new Meta(Type.VIDEO, Subtype.MOVIE, Platform.NONE, true, false);
        if (lower.startsWith("tv/anime") || lower.equals("anime")) return new Meta(Type.VIDEO, Subtype.ANIME, Platform.NONE, true, false);
        if (lower.startsWith("tv/doc")) return new Meta(Type.VIDEO, Subtype.DOCUMENTARY, Platform.NONE, true, false);
        if (lower.startsWith("tv")) return new Meta(Type.VIDEO, Subtype.TV_SERIES, Platform.NONE, true, false);
        if (lower.startsWith("xxx")) return new Meta(Type.VIDEO, Subtype.NONE, Platform.NONE, true, false);
        if (lower.equals("audio/video")) return new Meta(Type.VIDEO, Subtype.NONE, Platform.NONE, true, false);
        if (lower.contains("audiobook") || lower.contains("аудиокниг") || lower.contains("librivox")) return new Meta(Type.AUDIO, Subtype.AUDIOBOOK, Platform.NONE, true, false);
        if (lower.contains("podcast") || lower.contains("подкаст")) return new Meta(Type.AUDIO, Subtype.PODCAST, Platform.NONE, true, false);
        if (lower.equals("etree")) return new Meta(Type.AUDIO, Subtype.LIVE, Platform.NONE, true, false);
        if (lower.startsWith("audio")) return new Meta(Type.AUDIO, Subtype.NONE, Platform.NONE, true, false);
        if (lower.equals("pc/games") || lower.equals("games/pc")) return new Meta(Type.GAME, Subtype.GAME, Platform.WINDOWS, true, false);
        if (lower.equals("pc/iso")) return new Meta(Type.SYSTEM, Subtype.OS, Platform.NONE, false, true);
        if (lower.equals("pc/mac")) return new Meta(Type.SOFTWARE, Subtype.APP, Platform.MACOS, true, false);
        if (lower.equals("pc/mobile-android")) return new Meta(Type.SOFTWARE, Subtype.APP, Platform.ANDROID, true, false);
        if (lower.equals("pc/mobile-ios")) return new Meta(Type.SOFTWARE, Subtype.APP, Platform.IOS, true, false);
        if (lower.equals("pc/0day")) return new Meta(Type.SOFTWARE, Subtype.APP, Platform.WINDOWS, false, false);
        if (lower.equals("pc") || lower.startsWith("pc/")) return new Meta(Type.SOFTWARE, Subtype.NONE, Platform.NONE, false, false);
        if (lower.startsWith("console")) return new Meta(Type.GAME, Subtype.GAME, consoleFromText(lower), true, false);
        if (lower.startsWith("books/comics") || lower.contains("комикс") || lower.equals("comics")) return new Meta(Type.BOOK, Subtype.COMIC, Platform.NONE, true, false);
        if (lower.contains("manga") || lower.contains("манга")) return new Meta(Type.BOOK, Subtype.MANGA, Platform.NONE, true, false);
        if (lower.startsWith("books/mags") || lower.contains("magazine") || lower.contains("журнал")) return new Meta(Type.BOOK, Subtype.MAGAZINE, Platform.NONE, true, false);
        if (lower.equals("paper")) return new Meta(Type.BOOK, Subtype.PAPER, Platform.NONE, true, false);
        if (lower.equals("course")) return new Meta(Type.VIDEO, Subtype.COURSE, Platform.NONE, true, false);
        if (lower.equals("dataset") || lower.equals("data") || lower.startsWith("data/")) return new Meta(Type.DATA, Subtype.DATASET, Platform.NONE, true, false);
        if (lower.startsWith("books") || lower.equals("texts")) return new Meta(Type.BOOK, Subtype.NONE, Platform.NONE, true, false);

        // Internet Archive collections & free-text tracker / RuTracker forum names
        if (lower.contains("msdos_games") || lower.contains("classicpcgames") || lower.contains("consolelivingroom")) {
            return new Meta(Type.GAME, Subtype.GAME, Platform.RETRO, true, false);
        }
        if (lower.equals("software")) return new Meta(Type.SOFTWARE, Subtype.NONE, Platform.NONE, false, false);
        if (lower.contains("аниме") || lower.contains("anime")) return new Meta(Type.VIDEO, Subtype.ANIME, Platform.NONE, true, false);
        if (lower.contains("сериал") || lower.contains("мультсериал") || lower.contains("tv show") || lower.contains("tv series") || lower.contains("тв-шоу") || lower.contains("телепередач")) {
            return new Meta(Type.VIDEO, Subtype.TV_SERIES, Platform.NONE, true, false);
        }
        if (lower.contains("документальн") || lower.contains("documentar")) return new Meta(Type.VIDEO, Subtype.DOCUMENTARY, Platform.NONE, true, false);
        if (lower.contains("видеоурок") || lower.contains("обучающ") || lower.contains("лекци") || lower.contains("тренинг") || lower.contains("вебинар") || lower.contains("мастер-класс") || lower.contains("tutorial") || lower.contains("courses") || lower.contains("курс")) {
            return new Meta(Type.VIDEO, Subtype.COURSE, Platform.NONE, true, false);
        }
        if (lower.contains("фильм") || lower.contains("кино") || lower.contains("мультфильм") || lower.contains("movie") || lower.contains("film")) {
            return new Meta(Type.VIDEO, Subtype.MOVIE, Platform.NONE, true, false);
        }
        if (lower.contains("саундтрек") || lower.contains("soundtrack")) return new Meta(Type.AUDIO, Subtype.SOUNDTRACK, Platform.NONE, true, false);
        if (lower.contains("дискографи") || lower.contains("discograph")) return new Meta(Type.AUDIO, Subtype.DISCOGRAPHY, Platform.NONE, true, false);
        if (lower.contains("виртуальные инструмент") || lower.contains("синтезатор") || lower.contains("плагин") || lower.contains("обработки звука")
                || lower.contains("аудиоредактор") || lower.contains("секвенсор") || lower.contains("виртуальные студи") || lower.contains("работа со звуком")
                || lower.contains("vst") || lower.contains("daw")) {
            return new Meta(Type.SOFTWARE, Subtype.PLUGIN, osPlatformFromText(lower), true, false);
        }
        if (lower.contains("сэмпл") || lower.contains("библиотеки сэмпл") || lower.contains("библиотеки для сэмпл")
                || lower.contains("пресет") || lower.contains("банки звуков") || lower.contains("патчи") || lower.contains("лупы")
                || lower.contains("минусовк") || lower.contains("soundbank") || lower.contains("sample pack")) {
            return new Meta(Type.AUDIO, Subtype.SAMPLE_PACK, Platform.NONE, true, false);
        }
        if (lower.contains("концерт")) {
            if (lower.contains("видео") || lower.contains("dvd") || lower.contains("hd") || lower.contains("blu-ray")) {
                return new Meta(Type.VIDEO, Subtype.MOVIE, Platform.NONE, true, false);
            }
            return new Meta(Type.AUDIO, Subtype.LIVE, Platform.NONE, true, false);
        }
        if (lower.contains("музык") || lower.contains("music") || lower.contains("рок") || lower.contains("джаз") || lower.contains("lossless") || lower.contains("mp3")
                || lower.contains("электронн") || lower.contains("транс") || lower.contains("хаус") || lower.contains("техно")
                || lower.contains("рэп") || lower.contains("хип-хоп") || lower.contains("метал") || lower.contains("панк")
                || lower.contains("блюз") || lower.contains("классическ") || lower.contains("шансон") || lower.contains("регги")
                || lower.contains("фолк") || lower.contains("эмбиент") || lower.contains("инди") || lower.contains("альтернатив")
                || lower.contains("фанк") || lower.contains("соул") || lower.contains("инструментальн") || lower.contains("вокал")
                || lower.contains("поп-") || lower.contains("поп ") || lower.contains("flac") || lower.contains("hi-res") || lower.contains("vinyl")) {
            return new Meta(Type.AUDIO, Subtype.NONE, Platform.NONE, true, false);
        }
        if (lower.contains("игр") || lower.contains("game") || lower.contains("шутер") || lower.contains("симулятор") || lower.contains("стратег")
                || lower.contains("аркад") || lower.contains("квест") || lower.contains("ролевые") || lower.contains("экшен")
                || lower.contains("приключени") || lower.contains("русификатор") || lower.contains("моды")) {
            return new Meta(Type.GAME, Subtype.GAME, gamePlatformFromText(lower), true, false);
        }
        if (lower.contains("операционные системы") || lower.contains("дистрибутивы linux") || lower.contains("ос linux") || lower.contains("системы от microsoft") || lower.contains("системы по редакциям") || lower.equals("os") || lower.contains("operating system")) {
            return new Meta(Type.SYSTEM, Subtype.OS, osPlatformFromText(lower), true, false);
        }
        if (lower.contains("программ") || lower.contains("софт") || lower.contains("приложени") || lower.contains("app") || lower.contains("software")
                || lower.contains("видеоредактор") || lower.contains("графика") || lower.contains("дизайн") || lower.contains("сапр")
                || lower.contains("офис") || lower.contains("антивирус") || lower.contains("утилит") || lower.contains("драйвер")
                || lower.contains("прошивк") || lower.contains("навигац") || lower.contains("виртуализац") || lower.contains("веб-разработк")
                || lower.contains("системные") || lower.contains("шрифт") || lower.contains("текстур") || lower.contains("клипарт")) {
            return new Meta(Type.SOFTWARE, Subtype.APP, osPlatformFromText(lower), false, false);
        }
        if (lower.contains("книг") || lower.contains("литератур") || lower.contains("учебник") || lower.contains("book") || lower.contains("ebook")
                || lower.contains("фантастик") || lower.contains("детектив") || lower.contains("энциклопеди") || lower.contains("словарь")
                || lower.contains("справочник") || lower.contains("пособи") || lower.contains("самоучитель") || lower.contains("ноты") || lower.contains("табулатур")) {
            return new Meta(Type.BOOK, Subtype.EBOOK, Platform.NONE, true, false);
        }
        if (lower.contains("спорт") || lower.contains("передач") || lower.contains("спектакл")) {
            return new Meta(Type.VIDEO, Subtype.TV_SERIES, Platform.NONE, true, false);
        }
        return Meta.EMPTY;
    }

    private static Platform consoleFromText(String lower) {
        if (lower.contains("switch") || lower.contains("nintendo") || lower.contains("wii") || lower.contains("nds") || lower.contains("3ds")) return Platform.SWITCH;
        if (lower.contains("ps") || lower.contains("playstation")) return Platform.PLAYSTATION;
        if (lower.contains("xbox")) return Platform.XBOX;
        return Platform.RETRO;
    }

    private static Platform gamePlatformFromText(String lower) {
        if (lower.contains("switch") || lower.contains("nintendo")) return Platform.SWITCH;
        if (lower.contains("ps") || lower.contains("playstation")) return Platform.PLAYSTATION;
        if (lower.contains("xbox")) return Platform.XBOX;
        if (lower.contains("linux")) return Platform.LINUX;
        if (lower.contains("mac") || lower.contains("osx")) return Platform.MACOS;
        if (lower.contains("android")) return Platform.ANDROID;
        if (lower.contains("ios") || lower.contains("iphone") || lower.contains("ipad")) return Platform.IOS;
        if (lower.contains("dos") || lower.contains("retro") || lower.contains("старые игры")) return Platform.RETRO;
        if (lower.contains("windows") || lower.contains("pc")) return Platform.WINDOWS;
        return Platform.NONE;
    }

    private static Platform osPlatformFromText(String lower) {
        if (lower.contains("linux") || lower.contains("ubuntu") || lower.contains("debian")) return Platform.LINUX;
        if (lower.contains("macos") || lower.contains("mac os") || lower.contains("osx") || lower.contains("mac")) return Platform.MACOS;
        if (lower.contains("android")) return Platform.ANDROID;
        if (lower.contains("ios")) return Platform.IOS;
        if (lower.contains("bsd")) return Platform.BSD;
        if (lower.contains("windows") || lower.contains("microsoft")) return Platform.WINDOWS;
        return Platform.NONE;
    }

    // ---- Stage 2: Extension & Title Heuristics ----

    private record ExtHint(Type type, Subtype subtype, Platform softwarePlatform, Platform console, boolean osImage) {}

    private static ExtHint parseExtension(String link, String title) {
        String combined = (link.startsWith("magnet:") ? "" : link) + " " + title;
        if (EXT_AUDIOBOOK.matcher(combined).find()) return new ExtHint(Type.AUDIO, Subtype.AUDIOBOOK, Platform.NONE, Platform.NONE, false);
        if (EXT_COMIC.matcher(combined).find()) return new ExtHint(Type.BOOK, Subtype.COMIC, Platform.NONE, Platform.NONE, false);
        if (EXT_EBOOK.matcher(combined).find()) return new ExtHint(Type.BOOK, Subtype.EBOOK, Platform.NONE, Platform.NONE, false);
        if (EXT_SWITCH.matcher(combined).find()) return new ExtHint(Type.GAME, Subtype.GAME, Platform.NONE, Platform.SWITCH, false);
        if (EXT_RETRO.matcher(combined).find()) return new ExtHint(Type.GAME, Subtype.GAME, Platform.NONE, Platform.RETRO, false);
        if (EXT_WIN.matcher(combined).find()) return new ExtHint(Type.SOFTWARE, Subtype.APP, Platform.WINDOWS, Platform.NONE, false);
        if (EXT_MAC.matcher(combined).find()) return new ExtHint(Type.SOFTWARE, Subtype.APP, Platform.MACOS, Platform.NONE, false);
        if (EXT_LINUX.matcher(combined).find()) return new ExtHint(Type.SOFTWARE, Subtype.APP, Platform.LINUX, Platform.NONE, false);
        if (EXT_ANDROID.matcher(combined).find()) return new ExtHint(Type.SOFTWARE, Subtype.APP, Platform.ANDROID, Platform.NONE, false);
        if (EXT_IOS.matcher(combined).find()) return new ExtHint(Type.SOFTWARE, Subtype.APP, Platform.IOS, Platform.NONE, false);
        if (EXT_OS_IMAGE.matcher(combined).find()) return new ExtHint(Type.OTHER, Subtype.NONE, Platform.NONE, Platform.NONE, true);
        if (EXT_AUDIO.matcher(combined).find()) return new ExtHint(Type.AUDIO, Subtype.NONE, Platform.NONE, Platform.NONE, false);
        if (EXT_VIDEO.matcher(combined).find()) return new ExtHint(Type.VIDEO, Subtype.NONE, Platform.NONE, Platform.NONE, false);
        return new ExtHint(Type.OTHER, Subtype.NONE, Platform.NONE, Platform.NONE, false);
    }

    private record TitleSignal(
            boolean tvEpisode, boolean tvSource, boolean fansub, boolean anime, boolean documentary, boolean course, boolean videoSpec,
            boolean audiobook, boolean podcast, boolean discography, boolean soundtrack, boolean liveMusic, boolean samplePack, boolean audioSpec,
            boolean strongGame, boolean gameRepack, Platform console,
            boolean audioPlugin, boolean softwareCue, boolean semver,
            boolean manga, boolean comic, boolean magazine, boolean paper, boolean ebook,
            boolean dataCue
    ) {}

    private static TitleSignal parseTitle(String title) {
        Platform console = Platform.NONE;
        if (GAME_CONSOLE_SWITCH.matcher(title).find()) console = Platform.SWITCH;
        else if (GAME_CONSOLE_PS.matcher(title).find()) console = Platform.PLAYSTATION;
        else if (GAME_CONSOLE_XBOX.matcher(title).find()) console = Platform.XBOX;
        else if (GAME_CONSOLE_RETRO.matcher(title).find()) console = Platform.RETRO;

        return new TitleSignal(
                TV_EPISODE.matcher(title).find(),
                TV_SOURCE.matcher(title).find(),
                ANIME_FANSUB.matcher(title).find(),
                ANIME_CUE.matcher(title).find() || ANIME_FANSUB.matcher(title).find(),
                DOCUMENTARY_CUE.matcher(title).find(),
                COURSE_CUE.matcher(title).find(),
                VIDEO_SPEC.matcher(title).find(),
                AUDIOBOOK_CUE.matcher(title).find(),
                PODCAST_CUE.matcher(title).find(),
                DISCOGRAPHY_CUE.matcher(title).find(),
                SOUNDTRACK_CUE.matcher(title).find(),
                LIVE_MUSIC_CUE.matcher(title).find(),
                SAMPLE_PACK_CUE.matcher(title).find(),
                AUDIO_SPEC.matcher(title).find(),
                GAME_STRONG.matcher(title).find() && !SOFTWARE_REPACK.matcher(title).find(),
                GAME_REPACK.matcher(title).find() && !SOFTWARE_REPACK.matcher(title).find(),
                console,
                AUDIO_PLUGIN_CUE.matcher(title).find(),
                SOFTWARE_CUE.matcher(title).find() || SOFTWARE_REPACK.matcher(title).find(),
                SEMVER.matcher(title).find(),
                BOOK_MANGA.matcher(title).find(),
                BOOK_COMIC.matcher(title).find(),
                BOOK_MAGAZINE.matcher(title).find(),
                BOOK_PAPER.matcher(title).find(),
                BOOK_EBOOK.matcher(title).find(),
                DATA_CUE.matcher(title).find()
        );
    }

    private static boolean isBookArtifact(TitleSignal sig, ExtHint ext) {
        return ext.type == Type.BOOK || sig.ebook || sig.comic || sig.manga || sig.magazine || sig.paper;
    }

    private static Subtype pickBookSubtype(TitleSignal sig, ExtHint ext) {
        if (sig.manga) return Subtype.MANGA;
        if (sig.comic || ext.subtype == Subtype.COMIC) return Subtype.COMIC;
        if (sig.paper) return Subtype.PAPER;
        if (sig.magazine) return Subtype.MAGAZINE;
        return Subtype.EBOOK;
    }

    private static boolean isOsRelease(String title, ExtHint ext, String sourceId) {
        if ("ubuntu".equalsIgnoreCase(sourceId)) return true;
        if (LINUX_DISTRO.matcher(title).find() && (ext.osImage || OS_IMAGE_CUE.matcher(title).find() || !SOFTWARE_CUE.matcher(title).find())) {
            // Avoid classifying an app packaged for Ubuntu/Debian (e.g. "Firefox Ubuntu .deb") as an OS
            if (ext.softwarePlatform == Platform.LINUX && !ext.osImage) return false;
            return true;
        }
        if (BSD_DISTRO.matcher(title).find()) return true;
        if (WIN_OS_SUBJECT.matcher(title).find() && (ext.osImage || WIN_OS_EDITION.matcher(title).find())) return true;
        if (MAC_OS_SUBJECT.matcher(title).find() && (ext.osImage || ext.softwarePlatform == Platform.MACOS || title.toLowerCase(Locale.ROOT).contains("installer"))) return true;
        return false;
    }

    private static Subtype refineSubtype(Type type, Subtype current, TitleSignal sig, ExtHint ext) {
        return switch (type) {
            case VIDEO -> {
                if (current == Subtype.ANIME || sig.anime) yield Subtype.ANIME;
                if (current == Subtype.COURSE || sig.course) yield Subtype.COURSE;
                if (current == Subtype.DOCUMENTARY || sig.documentary) yield Subtype.DOCUMENTARY;
                if (current == Subtype.TV_SERIES || sig.tvEpisode || sig.tvSource) yield Subtype.TV_SERIES;
                yield current != Subtype.NONE ? current : Subtype.MOVIE;
            }
            case AUDIO -> {
                if (current == Subtype.AUDIOBOOK || sig.audiobook || ext.subtype == Subtype.AUDIOBOOK) yield Subtype.AUDIOBOOK;
                if (current == Subtype.PODCAST || sig.podcast) yield Subtype.PODCAST;
                if (current == Subtype.SAMPLE_PACK || sig.samplePack) yield Subtype.SAMPLE_PACK;
                if (current == Subtype.DISCOGRAPHY || sig.discography) yield Subtype.DISCOGRAPHY;
                if (current == Subtype.SOUNDTRACK || sig.soundtrack) yield Subtype.SOUNDTRACK;
                if (current == Subtype.LIVE || sig.liveMusic) yield Subtype.LIVE;
                yield current != Subtype.NONE ? current : Subtype.ALBUM;
            }
            case BOOK -> {
                if (current == Subtype.PAPER || sig.paper) yield Subtype.PAPER;
                if (current == Subtype.MANGA || sig.manga) yield Subtype.MANGA;
                if (current == Subtype.COMIC || sig.comic || ext.subtype == Subtype.COMIC) yield Subtype.COMIC;
                if (current == Subtype.MAGAZINE || sig.magazine) yield Subtype.MAGAZINE;
                yield current != Subtype.NONE ? current : Subtype.EBOOK;
            }
            case GAME -> Subtype.GAME;
            case SYSTEM -> Subtype.OS;
            case SOFTWARE -> (current == Subtype.PLUGIN || sig.audioPlugin) ? Subtype.PLUGIN : Subtype.APP;
            case DATA -> current != Subtype.NONE ? current : Subtype.DATASET;
            case OTHER -> Subtype.NONE;
        };
    }

    private static Platform refinePlatform(Type type, Platform current, String title, ExtHint ext, String sourceId) {
        if (type == Type.SYSTEM) {
            if ("ubuntu".equalsIgnoreCase(sourceId) || LINUX_DISTRO.matcher(title).find()) return Platform.LINUX;
            if (BSD_DISTRO.matcher(title).find()) return Platform.BSD;
            if (WIN_OS_SUBJECT.matcher(title).find()) return Platform.WINDOWS;
            if (MAC_OS_SUBJECT.matcher(title).find()) return Platform.MACOS;
            Platform detected = detectSoftwarePlatform(title, ext);
            return current != Platform.NONE ? current : detected;
        }
        if (type == Type.GAME) {
            if (ext.console != Platform.NONE) return ext.console;
            if (GAME_CONSOLE_SWITCH.matcher(title).find()) return Platform.SWITCH;
            if (GAME_CONSOLE_PS.matcher(title).find()) return Platform.PLAYSTATION;
            if (GAME_CONSOLE_XBOX.matcher(title).find()) return Platform.XBOX;
            if (GAME_CONSOLE_RETRO.matcher(title).find()) return Platform.RETRO;
            Platform sw = detectSoftwarePlatform(title, ext);
            if (sw != Platform.NONE && sw != Platform.CROSS_PLATFORM) return sw;
            return current != Platform.NONE ? current : Platform.WINDOWS;
        }
        if (type == Type.SOFTWARE) {
            Platform detected = detectSoftwarePlatform(title, ext);
            if (detected != Platform.NONE) return detected;
            return current;
        }
        return Platform.NONE;
    }

    private static Platform detectSoftwarePlatform(String title, ExtHint ext) {
        Set<Platform> found = EnumSet.noneOf(Platform.class);
        if (ext.softwarePlatform != Platform.NONE) found.add(ext.softwarePlatform);
        if (PLAT_WIN.matcher(title).find()) found.add(Platform.WINDOWS);
        if (PLAT_MAC.matcher(title).find()) found.add(Platform.MACOS);
        if (PLAT_LINUX.matcher(title).find()) found.add(Platform.LINUX);
        if (PLAT_ANDROID.matcher(title).find()) found.add(Platform.ANDROID);
        if (PLAT_IOS.matcher(title).find()) found.add(Platform.IOS);
        if (PLAT_BSD.matcher(title).find()) found.add(Platform.BSD);
        if (found.isEmpty()) return Platform.NONE;
        if (found.size() == 1) return found.iterator().next();
        // Prefer specific binary extension when present (e.g. "Linux Tool for Windows.exe" -> Windows)
        if (ext.softwarePlatform != Platform.NONE && found.size() == 2) return ext.softwarePlatform;
        int desktop = (found.contains(Platform.WINDOWS) ? 1 : 0) + (found.contains(Platform.MACOS) ? 1 : 0) + (found.contains(Platform.LINUX) ? 1 : 0);
        if (desktop >= 2) return Platform.CROSS_PLATFORM;
        if (found.contains(Platform.ANDROID)) return Platform.ANDROID;
        if (found.contains(Platform.IOS)) return Platform.IOS;
        return found.iterator().next();
    }

    private static Platform firstNonNone(Platform... candidates) {
        for (Platform p : candidates) if (p != null && p != Platform.NONE) return p;
        return Platform.NONE;
    }

    // ---- Display Formatting ----

    private static String formatLabel(Type type, Subtype subtype, Platform platform) {
        return switch (type) {
            case SYSTEM -> switch (platform) {
                case LINUX -> "Linux OS";
                case WINDOWS -> "Windows OS";
                case MACOS -> "macOS";
                case BSD -> "BSD OS";
                default -> "OS";
            };
            case SOFTWARE -> {
                if (subtype == Subtype.PLUGIN) {
                    yield platform != Platform.NONE ? platform.label + " plugin" : "Audio plugin";
                }
                yield platform != Platform.NONE ? platform.label : "Software";
            }
            case GAME -> switch (platform) {
                case WINDOWS -> "PC game";
                case LINUX -> "Linux game";
                case MACOS -> "macOS game";
                case ANDROID -> "Android game";
                case IOS -> "iOS game";
                case SWITCH -> "Switch";
                case PLAYSTATION -> "PlayStation";
                case XBOX -> "Xbox";
                case RETRO -> "Retro game";
                default -> "Game";
            };
            case VIDEO, AUDIO, BOOK, DATA -> subtype != Subtype.NONE ? subtype.label : "";
            case OTHER -> "";
        };
    }

    private static String formatSub(Type type, Subtype subtype, Platform platform) {
        return switch (type) {
            case SYSTEM -> platform != Platform.NONE ? platform.label : "";
            case SOFTWARE -> subtype == Subtype.PLUGIN ? Subtype.PLUGIN.label : platform != Platform.NONE ? platform.label : "";
            case GAME -> platform == Platform.WINDOWS ? "PC" : platform != Platform.NONE ? platform.label : "";
            case VIDEO, AUDIO, BOOK, DATA -> subtype != Subtype.NONE ? subtype.label : "";
            case OTHER -> "";
        };
    }

    /** Normalized lowercase ASCII-ish words for similarity helpers. */
    static List<String> normalizedWords(String text) {
        if (text == null || text.isBlank()) return List.of();
        String plain = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT).replaceAll("['’]", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return plain.isEmpty() ? List.of() : List.of(plain.split(" "));
    }
}
