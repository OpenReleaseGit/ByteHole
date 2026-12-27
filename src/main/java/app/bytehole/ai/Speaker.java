package app.bytehole.ai;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The program that turns text into sound. {@link Voice} runs it apart from the app, so that the voice is ready at once
 * while there is something to say, gives its memory back afterwards, and cannot take the downloads down with it.
 *
 * <p>It is started with the voice's folder. Each request is a voice number, a speed, a language and the text; each answer is the
 * sample rate, the number of samples and the samples as 16-bit sound. No samples means it did not work.
 */
public final class Speaker {
    private static final int STEPS = 8;

    // The structs of sherpa-onnx's c-api.h, one letter per field: P a pointer, i a whole number, f a fraction, | the end of a nested struct.
    private static final String MODELS = "PPPPfffP|" + "iiP" + "PPPPPffP|" + "PPPPfPPP|" + "PPPPfP|" + "PPPPPPffff|" + "PPPPPPPi|";
    private static final String CONFIG = MODELS + "PPPPPPP|" + "PiPf|", GENERATION = "ffiPiiPiPPPiPPi|";
    private static final String[] FILES = {"duration_predictor.int8.onnx", "text_encoder.int8.onnx", "vector_estimator.int8.onnx", "vocoder.int8.onnx", "tts.json", "unicode_indexer.bin", "voice.bin"};

    private Speaker() {}

    /** Where a field of a struct sits, by its place in the letters. The end of the letters gives the struct's size. */
    static int offset(String fields, int index) {
        int at = 0, field = 0;
        for (char c : fields.toCharArray()) {
            if (c == 'P' || c == '|') at = (at + 7) & ~7;
            if (c == '|') continue;
            if (field++ == index) return at;
            at += c == 'P' ? 8 : 4;
        }
        return at;
    }

    private static int count(String fields) { return fields.replace("|", "").length(); }

    public static void main(String[] args) throws Throwable {
        Path program = Path.of(args[0], "program").toAbsolutePath(), model = Path.of(args[0], "model").toAbsolutePath();
        // Whatever the library prints must not end up between the answers.
        DataOutputStream out = new DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), 1 << 16));
        DataInputStream in = new DataInputStream(System.in);
        try (Arena arena = Arena.ofConfined()) {
            boolean windows = Files.exists(program.resolve("onnxruntime.dll"));
            // The speech library needs this one, and only finds it when it is loaded already.
            System.load(program.resolve(windows ? "onnxruntime.dll" : "libonnxruntime.so").toString());
            SymbolLookup library = SymbolLookup.libraryLookup(program.resolve(windows ? "sherpa-onnx-c-api.dll" : "libsherpa-onnx-c-api.so"), arena);
            var pointer = ValueLayout.ADDRESS;
            MethodHandle create = handle(library, "SherpaOnnxCreateOfflineTts", FunctionDescriptor.of(pointer, pointer));
            MethodHandle generate = handle(library, "SherpaOnnxOfflineTtsGenerateWithConfig", FunctionDescriptor.of(pointer, pointer, pointer, pointer, pointer, pointer));
            MethodHandle destroy = handle(library, "SherpaOnnxDestroyOfflineTtsGeneratedAudio", FunctionDescriptor.ofVoid(pointer));

            MemorySegment config = arena.allocate(offset(CONFIG, count(CONFIG)), 8);
            int threads = count("PPPPfffP"), first = count(MODELS), rest = first + FILES.length;
            config.set(ValueLayout.JAVA_INT, offset(CONFIG, threads), Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4));
            config.set(pointer, offset(CONFIG, threads + 2), arena.allocateFrom("cpu"));
            for (int i = 0; i < FILES.length; i++) config.set(pointer, offset(CONFIG, first + i), arena.allocateFrom(model.resolve(FILES[i]).toString()));
            config.set(ValueLayout.JAVA_INT, offset(CONFIG, rest + 1), 1);
            config.set(ValueLayout.JAVA_FLOAT, offset(CONFIG, rest + 3), 1f);
            MemorySegment voice = (MemorySegment) create.invokeExact(config);
            if (voice.address() == 0) throw new IOException("the voice did not load");

            while (true) {
                int speaker = in.readInt();
                float speed = Math.clamp(in.readFloat(), 0.5f, 2f);
                String language = in.readUTF(), text = in.readUTF();
                try (Arena once = Arena.ofConfined()) {
                    MemorySegment how = once.allocate(offset(GENERATION, count(GENERATION)), 8);
                    how.set(ValueLayout.JAVA_FLOAT, 0, 1f);
                    how.set(ValueLayout.JAVA_FLOAT, 4, speed);
                    how.set(ValueLayout.JAVA_INT, 8, speaker);
                    how.set(ValueLayout.JAVA_INT, offset(GENERATION, 7), STEPS);
                    how.set(pointer, offset(GENERATION, 8), once.allocateFrom("{\"lang\":\"" + language + "\"}"));
                    MemorySegment sound = (MemorySegment) generate.invokeExact(voice, once.allocateFrom(text), how, MemorySegment.NULL, MemorySegment.NULL);
                    if (sound.address() == 0) {
                        out.writeInt(0);
                        out.writeInt(0);
                    } else {
                        write(sound.reinterpret(16), out);
                        destroy.invokeExact(sound);
                    }
                }
                out.flush();
            }
        } catch (EOFException e) {
            // The app closed the line: there is nothing left to say.
        }
        System.exit(0);
    }

    private static MethodHandle handle(SymbolLookup library, String name, FunctionDescriptor shape) {
        return Linker.nativeLinker().downcallHandle(library.find(name).orElseThrow(() -> new IllegalStateException(name + " is missing")), shape);
    }

    private static void write(MemorySegment sound, DataOutputStream out) throws IOException {
        int samples = sound.get(ValueLayout.JAVA_INT, 8), rate = sound.get(ValueLayout.JAVA_INT, 12);
        MemorySegment wave = sound.get(ValueLayout.ADDRESS, 0).reinterpret(4L * samples);
        out.writeInt(rate);
        out.writeInt(samples);
        for (int i = 0; i < samples; i++) out.writeShort((short) (Math.clamp(wave.getAtIndex(ValueLayout.JAVA_FLOAT, i), -1f, 1f) * 32767));
    }
}
