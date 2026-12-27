package app.bytehole.ai;

import app.bytehole.core.Config;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.win.Windows;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

/**
 * Speaks with Supertonic, a small and very fast voice, entirely on this PC. The voice is large, so it is fetched the
 * first time the user turns speech on. {@link Speaker} makes the sound a sentence or two at a time, so that the voice
 * phrases them as a person would, and the next part is made while the one before is heard. How fast it speaks, how
 * long it rests between sentences and how loud it is are the user's to set.
 */
public final class Voice implements AutoCloseable {
    public enum State { MISSING, FETCHING, READY, FAILED, BROKEN }

    /** A file to fetch. A checksum that differs means a damaged or swapped file, and it is not used. */
    private record Part(String url, long size, String sha256) {}

    /** Words said in one breath, and the silence after them. */
    record Phrase(String text, int pauseMillis) {}

    /** Takes sound as it is made: 16-bit samples, lowest byte first. */
    interface Ear { void hear(byte[] sound, int rate) throws LineUnavailableException; }

    private static final Part MODEL = new Part("https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
            128_774_318, "82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427");
    private static final Part PROGRAM = new Part("https://files.pythonhosted.org/packages/17/1c/c257f40d17c228c627961f7d65fbb2aa4397c7393cb6779b99eeb32f9947/sherpa_onnx_core-2.0.4-py3-none-win_amd64.whl",
            18_346_926, "c4ae7a06bedc35b52f1278c2dbddd5d33758ae0573a11357bcf87577c8502574");
    public static final long DOWNLOAD_BYTES = MODEL.size + PROGRAM.size;
    /** Names the voice that is on this PC, so that a newer app knows to fetch another. */
    private static final String EDITION = "supertonic-3 sherpa-onnx-2.0.4";
    /** The voices in the order the model has them. The names are ours. */
    public static final List<String> SPEAKERS = List.of("clara", "mia", "grace", "ruby", "lily", "leo", "marcus", "james", "noah", "henry");
    private static final int LONGEST = 420, BRIEF = 260, WAITING = 3, IDLE_SECONDS = 600, SLOWEST_PHRASE_SECONDS = 40;
    /** A part is made in one go. The first is kept short so that the voice starts soon; later ones may hold a few sentences. */
    private static final int OPENING = 25, FIRST_PART = 90, PART = 220, LONGEST_PART = 320;
    private static final int REST_MILLIS = 320, BREATH_MILLIS = 120;
    /** Sound is held back until this much is ready, so that a short opening is not followed by a gap. */
    private static final double HEAD_START_SECONDS = 1.4;
    private static final Pattern END = Pattern.compile("(\\.{2,}|\u2026|[.!?]+)(?=\\s|$)");

    private final Path folder;
    private final Config config;
    private final ScheduledThreadPoolExecutor speaking = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("voice").factory());
    private final AtomicInteger waiting = new AtomicInteger(), hushes = new AtomicInteger();
    private volatile State state;
    private volatile long fetched;
    private volatile SourceDataLine playing;
    private volatile Process program;
    private ScheduledFuture<?> rest;

    Voice(Path data, Config config) {
        this.folder = data.resolve("voice");
        this.config = config;
        this.state = isFetched() ? State.READY : State.MISSING;
    }

    private boolean isFetched() {
        try {
            return Files.readString(folder.resolve("ready")).equals(EDITION);
        } catch (IOException e) {
            return false;
        }
    }

    public State state() { return state; }

    public double progress() { return Math.min(1, (double) fetched / DOWNLOAD_BYTES); }

    /** Call when the voice setting changes: fetches the voice when it is needed, and falls silent when it is not. */
    public synchronized void settingChanged() {
        if (!Settings.on(config, "voice")) {
            hush();
            return;
        }
        if (state == State.READY || state == State.FETCHING || !Windows.PRESENT) return;
        state = State.FETCHING;
        fetched = 0;
        Thread.ofVirtual().name("voice-fetch").start(() -> {
            try {
                fetch();
                state = State.READY;
                say("Hi, this is ByteHole. I'll speak up when something needs you.");
            } catch (IOException | NoSuchAlgorithmException e) {
                Log.error("Could not fetch the voice", e);
                state = State.FAILED;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                state = State.FAILED;
            }
        });
    }

    /** Gets the voice ready to speak, which takes a moment, so that the words to come are heard without a wait. */
    public void warm() {
        if (state != State.READY || !Settings.on(config, "voice")) return;
        speaking.execute(() -> {
            try {
                program();
                restLater();
            } catch (IOException e) {
                Log.info("Could not start the voice: " + e);
            }
        });
    }

    private void restLater() {
        if (rest != null) rest.cancel(false);
        rest = speaking.schedule(this::stopProgram, IDLE_SECONDS, TimeUnit.SECONDS);
    }

    /** Speaks when the user wants that, and returns at once. False means the words will not be heard. */
    public boolean say(String text) {
        if (state != State.READY || !Settings.on(config, "voice")) return false;
        String words = spoken(text);
        if (words.isEmpty() || waiting.get() >= WAITING) return false;
        waiting.incrementAndGet();
        int asked = hushes.get();
        speaking.execute(() -> {
            try {
                if (asked == hushes.get() && Settings.on(config, "voice")) aloud(words, asked);
            } catch (IOException e) {
                Log.error("The voice did not work", e);
                stopProgram();
                state = State.BROKEN;
            } catch (LineUnavailableException | IllegalArgumentException e) {
                Log.info("Could not speak: " + e);
            } finally {
                waiting.decrementAndGet();
                restLater();
            }
        });
        return true;
    }

    /** Stops talking, and drops what was still to be said. */
    public void hush() {
        hushes.incrementAndGet();
        SourceDataLine line = playing;
        if (line != null) line.close();
    }

    /** What is worth hearing: whole sentences up to a limit, without the marks that only make sense on screen. */
    static String spoken(String text) {
        String plain = text.replaceAll("https?://\\S+", "").replaceAll("[*`#<>|\\[\\]\"]", "").replace('_', ' ')
                .replaceAll("(?i)(?<=\\w)\\.(iso|mkv|mp4|avi|mp3|flac|zip|rar|7z|exe|epub|pdf|torrent)\\b", "").replaceAll("\\s+", " ")
                // Commas in a row were once asked for as pauses. They only make the voice stumble.
                .replaceAll(",(\\s*,)+", ",")
                .replaceAll("(?<=\\d) ?MB/s", " megabytes per second").replaceAll("(?<=\\d) ?KB/s", " kilobytes per second").replaceAll("(?<=\\d) ?GB\\b", " gigabytes")
                .replaceAll("(?<=\\d) ?Mbps", " megabits per second").strip();
        if (plain.length() <= LONGEST) return plain;
        int end = plain.lastIndexOf(". ", LONGEST);
        return end > 40 ? plain.substring(0, end + 1) : plain.substring(0, plain.lastIndexOf(' ', LONGEST)) + ".";
    }

    /** A long answer is for reading. Its opening is spoken, and the rest is left on screen. */
    static String brief(String text) {
        String plain = spoken(text.replaceAll("(?m)^\\s*([-\u2022]|\\d+[.)])\\s+.*$", ""));
        if (plain.length() <= BRIEF) return plain;
        StringBuilder out = new StringBuilder();
        for (String sentence : sentences(plain)) {
            if (!out.isEmpty() && out.length() + sentence.length() > BRIEF) break;
            out.append(out.isEmpty() ? "" : " ").append(sentence);
            if (out.length() > BRIEF) break;
        }
        return out + " The rest is on screen.";
    }

    private static List<String> sentences(String words) {
        List<String> all = new ArrayList<>();
        Matcher ends = END.matcher(words);
        int from = 0;
        while (ends.find()) {
            String sentence = words.substring(from, ends.end()).strip();
            // "e.g." and initials are not the end of anything.
            if (sentence.length() - ends.group().length() < 3 || words.substring(from, ends.start()).matches(".*\\b\\p{L}")) continue;
            all.add(sentence);
            from = ends.end();
        }
        String last = words.substring(from).strip();
        if (last.chars().anyMatch(Character::isLetterOrDigit)) all.add(last + ".");
        return all;
    }

    /**
     * Splits words into the parts that are made in one go: whole sentences, several together when they are short, so that
     * the voice keeps its own rhythm inside them. {@code rest} scales the silence between parts, 1 being the usual.
     */
    static List<Phrase> phrases(String words, double rest) {
        List<Phrase> all = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        for (String sentence : sentences(words)) {
            for (String piece : pieces(sentence)) {
                // The opening is made alone unless it is only a word or two, so that the voice starts soon.
                boolean opening = all.isEmpty();
                if (!part.isEmpty() && (opening && part.length() >= OPENING || part.length() + 1 + piece.length() > (opening ? FIRST_PART : PART))) {
                    all.add(new Phrase(part.toString(), (int) ((part.charAt(part.length() - 1) == ',' ? BREATH_MILLIS : REST_MILLIS) * rest)));
                    part.setLength(0);
                }
                part.append(part.isEmpty() ? "" : " ").append(piece);
            }
        }
        if (!part.isEmpty()) all.add(new Phrase(part.toString(), 0));
        return all;
    }

    /** A sentence too long to make in one go is cut at a comma near its middle. */
    private static List<String> pieces(String sentence) {
        if (sentence.length() <= LONGEST_PART) return List.of(sentence);
        int middle = sentence.length() / 2, cut = sentence.lastIndexOf(", ", middle);
        if (cut < 40) cut = sentence.indexOf(", ", middle);
        if (cut < 0) cut = sentence.lastIndexOf(' ', middle) - 1;
        if (cut < 0) return List.of(sentence);
        List<String> out = new ArrayList<>(pieces(sentence.substring(0, cut + 1).strip()));
        out.addAll(pieces(sentence.substring(cut + 1).strip()));
        return out;
    }

    private double rest() {
        return switch (Settings.get(config, "voicePause")) { case "long" -> 1.8; case "normal" -> 1; default -> 0.5; };
    }

    private void aloud(String words, int asked) throws IOException, LineUnavailableException {
        double gain = Settings.number(config, "voiceVolume") / 100.0;
        long[] ready = {0};
        boolean[] started = {false};
        try {
            sound(words, Math.max(0, SPEAKERS.indexOf(Settings.get(config, "voiceName"))), Settings.number(config, "voiceSpeed") / 100f, rest(), (sound, rate) -> {
                SourceDataLine line = playing;
                if (line == null) {
                    AudioFormat format = new AudioFormat(rate, 16, 1, true, false);
                    line = AudioSystem.getSourceDataLine(format);
                    // Long enough that the next part is ready before this one has been heard.
                    line.open(format, rate * 2 * 12);
                    playing = line;
                }
                if (!started[0] && (ready[0] += sound.length) >= rate * 2 * HEAD_START_SECONDS) {
                    started[0] = true;
                    line.start();
                }
                line.write(quieter(sound, gain), 0, sound.length);
            }, () -> asked != hushes.get());
            SourceDataLine line = playing;
            if (line != null && asked == hushes.get()) {
                if (!started[0]) line.start();
                line.drain();
            }
        } finally {
            SourceDataLine line = playing;
            playing = null;
            if (line != null) line.close();
        }
    }

    /** Turns 16-bit sound down, lowest byte first. */
    static byte[] quieter(byte[] sound, double gain) {
        if (gain >= 1) return sound;
        for (int i = 0; i + 1 < sound.length; i += 2) {
            int sample = (int) ((short) (sound[i + 1] << 8 | sound[i] & 0xff) * gain);
            sound[i] = (byte) sample;
            sound[i + 1] = (byte) (sample >> 8);
        }
        return sound;
    }

    /** Makes the sound of the words, part by part, with the rests in between. {@code speed} is 1 for the voice's own pace. */
    void sound(String words, int speaker, float speed, double rest, Ear ear, BooleanSupplier enough) throws IOException, LineUnavailableException {
        // Text with accents or another alphabet is not English, and the voice then works out the language by itself.
        String language = words.chars().filter(Character::isLetter).allMatch(c -> c < 128) ? "en" : "na";
        Process program = program();
        DataOutputStream to = new DataOutputStream(program.getOutputStream());
        DataInputStream from = new DataInputStream(new BufferedInputStream(program.getInputStream(), 1 << 16));
        for (Phrase phrase : phrases(words, rest)) {
            if (enough.getAsBoolean()) return;
            CompletableFuture<Void> patience = CompletableFuture.runAsync(program::destroyForcibly, CompletableFuture.delayedExecutor(SLOWEST_PHRASE_SECONDS, TimeUnit.SECONDS));
            int rate;
            byte[] sound;
            try {
                java.io.ByteArrayOutputStream request = new java.io.ByteArrayOutputStream();
                DataOutputStream fields = new DataOutputStream(request);
                fields.writeInt(speaker);
                fields.writeFloat(speed);
                fields.writeUTF(language);
                fields.writeUTF(phrase.text);
                to.write(request.toByteArray());
                to.flush();
                rate = from.readInt();
                sound = from.readNBytes(from.readInt() * 2);
            } finally {
                patience.cancel(false);
            }
            if (sound.length == 0) throw new IOException("the voice program made no sound");
            if (!enough.getAsBoolean()) ear.hear(trimmed(sound, rate, phrase.pauseMillis), rate);
        }
    }

    /** The voice leaves uneven silence around a phrase. This cuts it off, puts the wanted pause after it and turns the bytes around for the sound card. */
    static byte[] trimmed(byte[] sound, int rate, int pauseMillis) {
        int samples = sound.length / 2, first = 0, last = samples - 1, quiet = 330;
        while (first < last && Math.abs(sample(sound, first)) < quiet) first++;
        while (last > first && Math.abs(sample(sound, last)) < quiet) last--;
        first = Math.max(0, first - rate / 40);
        last = Math.min(samples - 1, last + rate / 20);
        byte[] out = new byte[(last - first + 1 + (int) ((long) rate * pauseMillis / 1000)) * 2];
        for (int i = first, at = 0; i <= last; i++) {
            out[at++] = sound[2 * i + 1];
            out[at++] = sound[2 * i];
        }
        return out;
    }

    private static int sample(byte[] sound, int i) { return (short) (sound[2 * i] << 8 | sound[2 * i + 1] & 0xff); }

    private Process program() throws IOException {
        Process running = program;
        if (running != null && running.isAlive()) return running;
        Path java = Path.of(System.getProperty("java.home"), "bin", Windows.PRESENT ? "javaw.exe" : "java");
        ProcessBuilder builder = new ProcessBuilder(java.toString(), "-Xmx96m", "-XX:+UseSerialGC", "--enable-native-access=ALL-UNNAMED",
                "-cp", jar().toString(), Speaker.class.getName(), folder.toString()).redirectError(ProcessBuilder.Redirect.DISCARD);
        for (String name : List.of("JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", "LD_PRELOAD")) builder.environment().remove(name);
        return program = builder.start();
    }

    private static Path jar() throws IOException {
        try {
            return Path.of(Speaker.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }

    /** Gives the memory back. The next words start it again. */
    private void stopProgram() {
        Process running = program;
        program = null;
        if (running != null) running.destroy();
    }

    // ---- Fetching ----

    private void fetch() throws IOException, InterruptedException, NoSuchAlgorithmException {
        stopProgram();
        delete(folder);
        Path program = Files.createDirectories(folder.resolve("program")), model = Files.createDirectories(folder.resolve("model"));
        Path file = download(PROGRAM);
        unzip(file, program);
        Files.delete(file);
        file = download(MODEL);
        untar(file, model);
        Files.delete(file);
        if (!Files.exists(program.resolve("sherpa-onnx-c-api.dll")) || !Files.exists(model.resolve("voice.bin"))) throw new IOException("the download is not complete");
        Files.writeString(folder.resolve("ready"), EDITION);
    }

    private Path download(Part part) throws IOException, InterruptedException, NoSuchAlgorithmException {
        Path file = folder.resolve("part.tmp");
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build()) {
            HttpResponse<InputStream> reply = client.send(HttpRequest.newBuilder(URI.create(part.url)).header("User-Agent", "ByteHole").build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = new DigestInputStream(reply.body(), digest); var out = Files.newOutputStream(file)) {
                if (reply.statusCode() != 200) throw new IOException("the voice download answered with error " + reply.statusCode());
                byte[] buffer = new byte[1 << 16];
                long left = part.size;
                for (int n; (n = in.read(buffer)) > 0; ) {
                    if ((left -= n) < 0) throw new IOException("the voice download is larger than expected");
                    out.write(buffer, 0, n);
                    fetched += n;
                }
            }
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(part.sha256)) throw new IOException("the voice download is damaged");
        return file;
    }

    /** Takes only the libraries. */
    static void unzip(Path file, Path target) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                String name = e.getName().substring(e.getName().lastIndexOf('/') + 1);
                if (name.endsWith(".dll")) Files.copy(in, target.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** Unpacks the model without the folder it comes in. */
    static void untar(Path file, Path target) throws IOException {
        try (TarArchiveInputStream in = new TarArchiveInputStream(new BZip2CompressorInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16)))) {
            for (TarArchiveEntry e; (e = in.getNextEntry()) != null; ) {
                String name = e.getName().replaceFirst("^(\\./)?[^/]+/?", "");
                Path path = target.resolve(name).normalize();
                if (name.isEmpty() || !path.startsWith(target)) continue;
                if (e.isDirectory()) Files.createDirectories(path);
                else if (e.isFile()) {
                    Files.createDirectories(path.getParent());
                    Files.copy(in, path, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void delete(Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (Stream<Path> all = Files.walk(folder)) {
            for (Path path : all.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    @Override
    public void close() {
        hush();
        speaking.shutdownNow();
        stopProgram();
    }
}
