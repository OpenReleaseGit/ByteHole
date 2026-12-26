package app.bytehole.ai;

import app.bytehole.core.Config;
import app.bytehole.core.Log;
import app.bytehole.core.Settings;
import app.bytehole.win.Windows;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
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
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.LineEvent;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.UnsupportedAudioFileException;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

/**
 * Speaks with Kokoro, one of the voices the Voicebox studio uses, entirely on this PC. The voice is large, so it is
 * fetched the first time the user turns speech on. It runs as a program of its own, only while there is something to say.
 */
public final class Voice implements AutoCloseable {
    public enum State { MISSING, FETCHING, READY, FAILED, BROKEN }

    /** A file to fetch. A checksum that differs means a damaged or swapped file, and it is not used. */
    private record Part(String url, long size, String sha256) {}

    private static final Part MODEL = new Part("https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2",
            103_248_205, "c9f0dd393615805b0bab050c340834d5e684e732aec91c0e860cd30e982c08bd");
    private static final List<Part> PROGRAM = List.of(
            new Part("https://files.pythonhosted.org/packages/38/b9/ad8cd468f0adb37f2701c5067d5b19b141bf815c6434a8749b02d688f3b9/sherpa_onnx_bin-1.13.8-py3-none-win_amd64.whl",
                    18_148_074, "9549d3c1a9ec325fb7315006407ffde5bdeee99f3625c03d0b7967009e869a9a"),
            new Part("https://files.pythonhosted.org/packages/94/38/64356ad97f68fffcf01fe7545407ad18a2ea86c1ffae5b0950f7fac73638/sherpa_onnx_core-1.13.8-py3-none-win_amd64.whl",
                    16_903_581, "5579e80196d516e6dae23c8f629292ce3142ab8869925d32b94612fd86f93733"));
    public static final long DOWNLOAD_BYTES = MODEL.size + PROGRAM.stream().mapToLong(Part::size).sum();
    private static final String EXE = "sherpa-onnx-offline-tts.exe";
    /** Where each voice sits in the model. */
    private static final Map<String, Integer> SPEAKERS = Map.of("bella", 1, "nicole", 2, "sarah", 3, "sky", 4, "adam", 5, "michael", 6,
            "emma", 7, "isabella", 8, "george", 9, "lewis", 10);
    private static final int LONGEST = 320, WAITING = 3;

    private final Path folder;
    private final Config config;
    private final ExecutorService speaking = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("voice").factory());
    private final java.util.concurrent.atomic.AtomicInteger waiting = new java.util.concurrent.atomic.AtomicInteger();
    private volatile State state;
    private volatile long fetched;
    private volatile Clip playing;

    Voice(Path data, Config config) {
        this.folder = data.resolve("voice");
        this.config = config;
        this.state = Files.exists(folder.resolve("ready")) ? State.READY : State.MISSING;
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

    /** Speaks when the user wants that. Returns at once; when a lot is waiting, the rest stays text only. */
    public void say(String text) {
        if (state != State.READY || !Settings.on(config, "voice")) return;
        String words = spoken(text);
        if (words.isEmpty() || waiting.get() >= WAITING) return;
        waiting.incrementAndGet();
        speaking.execute(() -> {
            Path sound = folder.resolve("speech.wav");
            try {
                if (Settings.on(config, "voice") && synthesize(words, sound)) play(sound);
            } catch (IOException e) {
                Log.error("The voice program did not start", e);
                state = State.BROKEN;
            } catch (UnsupportedAudioFileException | LineUnavailableException | IllegalArgumentException e) {
                Log.info("Could not speak: " + e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                waiting.decrementAndGet();
            }
        });
    }

    public void hush() {
        Clip clip = playing;
        if (clip != null) clip.stop();
    }

    /** What is worth hearing: whole sentences up to a limit, without the marks that only make sense on screen. */
    static String spoken(String text) {
        String plain = text.replaceAll("https?://\\S+", "").replaceAll("[*_`#<>|\\[\\]\"]", "").replaceAll("\\s+", " ")
                .replaceAll("(?<=\\d) ?MB/s", " megabytes per second").replaceAll("(?<=\\d) ?KB/s", " kilobytes per second").replaceAll("(?<=\\d) ?GB\\b", " gigabytes")
                .replaceAll("(?<=\\d) ?Mbps", " megabits per second").strip();
        if (plain.length() <= LONGEST) return plain;
        int end = plain.lastIndexOf(". ", LONGEST);
        return end > 40 ? plain.substring(0, end + 1) : plain.substring(0, plain.lastIndexOf(' ', LONGEST)) + ".";
    }

    private boolean synthesize(String words, Path sound) throws IOException, InterruptedException {
        Path model = folder.resolve("model");
        Process process = new ProcessBuilder(folder.resolve("program").resolve(EXE).toString(),
                "--kokoro-model=" + model.resolve("model.int8.onnx"), "--kokoro-voices=" + model.resolve("voices.bin"), "--kokoro-tokens=" + model.resolve("tokens.txt"),
                "--kokoro-data-dir=" + model.resolve("espeak-ng-data"), "--num-threads=" + Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4),
                "--sid=" + SPEAKERS.get(Settings.get(config, "voiceName")), "--output-filename=" + sound, words)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) process.destroyForcibly();
        else if (process.exitValue() == 0) return true;
        Log.info("The voice program failed");
        state = State.BROKEN;
        return false;
    }

    private void play(Path sound) throws IOException, UnsupportedAudioFileException, LineUnavailableException, InterruptedException {
        try (AudioInputStream in = AudioSystem.getAudioInputStream(sound.toFile()); Clip clip = AudioSystem.getClip()) {
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            clip.addLineListener(event -> { if (event.getType() == LineEvent.Type.STOP) done.countDown(); });
            clip.open(in);
            playing = clip;
            clip.start();
            done.await(90, TimeUnit.SECONDS);
        } finally {
            playing = null;
        }
    }

    // ---- Fetching ----

    private void fetch() throws IOException, InterruptedException, NoSuchAlgorithmException {
        delete(folder);
        Path program = Files.createDirectories(folder.resolve("program")), model = Files.createDirectories(folder.resolve("model"));
        for (Part part : PROGRAM) {
            Path file = download(part);
            unzip(file, program);
            Files.delete(file);
        }
        Path file = download(MODEL);
        untar(file, model);
        Files.delete(file);
        if (!Files.exists(program.resolve(EXE)) || !Files.exists(model.resolve("model.int8.onnx"))) throw new IOException("the download is not complete");
        Files.writeString(folder.resolve("ready"), "");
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

    /** Takes only the speech program and the libraries next to it. */
    static void unzip(Path file, Path target) throws IOException {
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                String name = e.getName().substring(e.getName().lastIndexOf('/') + 1);
                if (name.equals(EXE) || name.endsWith(".dll")) Files.copy(in, target.resolve(name), StandardCopyOption.REPLACE_EXISTING);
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
    }
}
