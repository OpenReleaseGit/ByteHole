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
import java.util.function.Consumer;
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
 * first time the user turns speech on. {@link Speaker} makes the sound one phrase at a time, and the pauses between
 * phrases are put in here: a comma is a short breath, more commas in a row a longer one. Everything it says is sent
 * through a {@link Radio}.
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
    private static final int LONGEST = 420, WAITING = 3, IDLE_SECONDS = 90, SLOWEST_PHRASE_SECONDS = 40;
    private static final Pattern BREAK = Pattern.compile("(,(?:\\s*,)*|\\.{2,}|\u2026|[.!?]+|[;:]|\\s[\u2013\u2014-])(?=\\s|$)");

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

    /** Speaks when the user wants that, and returns at once. False means the words will not be heard. */
    public boolean say(String text) { return say(text, all -> { }); }

    /** Also reports when it is over, and whether every word was heard. Not called when this returns false. */
    public boolean say(String text, Consumer<Boolean> done) {
        if (state != State.READY || !Settings.on(config, "voice")) return false;
        String words = spoken(text);
        if (words.isEmpty() || waiting.get() >= WAITING) return false;
        waiting.incrementAndGet();
        int asked = hushes.get();
        speaking.execute(() -> {
            boolean all = false;
            try {
                if (asked == hushes.get() && Settings.on(config, "voice")) {
                    aloud(words, asked);
                    all = asked == hushes.get();
                }
            } catch (IOException e) {
                Log.error("The voice did not work", e);
                stopProgram();
                state = State.BROKEN;
            } catch (LineUnavailableException | IllegalArgumentException e) {
                Log.info("Could not speak: " + e);
            } finally {
                waiting.decrementAndGet();
                if (rest != null) rest.cancel(false);
                rest = speaking.schedule(this::stopProgram, IDLE_SECONDS, TimeUnit.SECONDS);
                done.accept(all);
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
                .replaceAll("(?<=\\d) ?MB/s", " megabytes per second").replaceAll("(?<=\\d) ?KB/s", " kilobytes per second").replaceAll("(?<=\\d) ?GB\\b", " gigabytes")
                .replaceAll("(?<=\\d) ?Mbps", " megabits per second").strip();
        if (plain.length() <= LONGEST) return plain;
        int end = plain.lastIndexOf(". ", LONGEST);
        return end > 40 ? plain.substring(0, end + 1) : plain.substring(0, plain.lastIndexOf(' ', LONGEST)) + ".";
    }

    /** Splits words where a person would breathe. A comma right after a word or two, as in "Hi, you", is said in one go. */
    static List<Phrase> phrases(String words) {
        List<Phrase> all = new ArrayList<>();
        Matcher breaks = BREAK.matcher(words);
        int from = 0;
        while (breaks.find()) {
            String mark = breaks.group().strip(), before = words.substring(from, breaks.start()).strip();
            int commas = (int) mark.chars().filter(c -> c == ',').count();
            if (before.isEmpty() || commas == 1 && before.length() < 6) continue;
            int pause = commas > 0 ? Math.min(200 + 250 * (commas - 1), 1500) : switch (mark.charAt(0)) {
                case ';', ':' -> 330;
                case '\u2013', '\u2014', '-' -> 280;
                case '\u2026' -> 700;
                case '.' -> mark.length() > 1 ? 700 : 480;
                default -> 480;
            };
            all.add(new Phrase(before + ("!?".indexOf(mark.charAt(0)) >= 0 ? mark.substring(0, 1) : pause >= 480 && commas == 0 ? "." : ","), pause));
            from = breaks.end();
        }
        String last = words.substring(from).strip();
        if (last.chars().anyMatch(Character::isLetterOrDigit)) all.add(new Phrase(last + ".", 0));
        return all;
    }

    private void aloud(String words, int asked) throws IOException, LineUnavailableException {
        try {
            sound(words, Math.max(0, SPEAKERS.indexOf(Settings.get(config, "voiceName"))), (sound, rate) -> {
                SourceDataLine line = playing;
                if (line == null) {
                    AudioFormat format = new AudioFormat(rate, 16, 1, true, false);
                    line = AudioSystem.getSourceDataLine(format);
                    // Long enough that the next phrase is ready before this one has been heard.
                    line.open(format, rate * 2 * 8);
                    playing = line;
                    line.start();
                }
                line.write(sound, 0, sound.length);
            }, () -> asked != hushes.get());
            if (playing != null && asked == hushes.get()) playing.drain();
        } finally {
            SourceDataLine line = playing;
            playing = null;
            if (line != null) line.close();
        }
    }

    /** Makes one radio transmission of the words, phrase by phrase, with the pauses in between. */
    void sound(String words, int speaker, Ear ear, BooleanSupplier enough) throws IOException, LineUnavailableException {
        // Text with accents or another alphabet is not English, and the voice then works out the language by itself.
        String language = words.chars().filter(Character::isLetter).allMatch(c -> c < 128) ? "en" : "na";
        Process program = program();
        DataOutputStream to = new DataOutputStream(program.getOutputStream());
        DataInputStream from = new DataInputStream(new BufferedInputStream(program.getInputStream(), 1 << 16));
        Radio radio = null;
        int heard = 0;
        for (Phrase phrase : phrases(words)) {
            if (enough.getAsBoolean()) return;
            CompletableFuture<Void> patience = CompletableFuture.runAsync(program::destroyForcibly, CompletableFuture.delayedExecutor(SLOWEST_PHRASE_SECONDS, TimeUnit.SECONDS));
            int rate;
            byte[] sound;
            try {
                java.io.ByteArrayOutputStream request = new java.io.ByteArrayOutputStream();
                DataOutputStream fields = new DataOutputStream(request);
                fields.writeInt(speaker);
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
            if (enough.getAsBoolean()) return;
            if (radio == null) {
                radio = new Radio(rate, System.nanoTime());
                ear.hear(bytes(radio.open()), rate);
            }
            ear.hear(bytes(radio.speak(trimmed(sound, rate, phrase.pauseMillis))), rate);
            heard = rate;
        }
        if (radio != null) ear.hear(bytes(radio.close()), heard);
    }

    /** The voice leaves uneven silence around a phrase. This cuts it off and puts the wanted pause after it. */
    static float[] trimmed(byte[] sound, int rate, int pauseMillis) {
        int samples = sound.length / 2, first = 0, last = samples - 1, quiet = 330;
        while (first < last && Math.abs(sample(sound, first)) < quiet) first++;
        while (last > first && Math.abs(sample(sound, last)) < quiet) last--;
        first = Math.max(0, first - rate / 40);
        last = Math.min(samples - 1, last + rate / 20);
        float[] out = new float[last - first + 1 + (int) ((long) rate * pauseMillis / 1000)];
        for (int i = first; i <= last; i++) out[i - first] = sample(sound, i) / 32768f;
        return out;
    }

    /** For the sound card: 16 bits a sample, lowest byte first. */
    private static byte[] bytes(float[] sound) {
        byte[] out = new byte[sound.length * 2];
        for (int i = 0; i < sound.length; i++) {
            int value = Math.round(Math.clamp(sound[i], -1f, 1f) * 32767);
            out[2 * i] = (byte) value;
            out[2 * i + 1] = (byte) (value >> 8);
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
