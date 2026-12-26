package app.bytehole.win;

import app.bytehole.core.Log;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/** The few Win32 calls the app needs. Every method does nothing on other systems. */
public final class Windows {
    public static final boolean PRESENT = System.getProperty("os.name").startsWith("Windows");

    private static final int HIGH_PRIORITY_CLASS = 0x80;
    private static final int PROCESS_POWER_THROTTLING = 4;
    private static final int EXECUTION_SPEED_AND_TIMER = 0x1 | 0x4;
    private static final int ES_CONTINUOUS = 0x80000000, ES_SYSTEM_REQUIRED = 0x1;

    /** Sharing reading and writing but not deleting; the last flag is what lets a folder be opened at all. */
    private static final int GENERIC_READ = 0x80000000, SHARE_READ = 0x1, SHARE_READ_WRITE = 0x1 | 0x2, OPEN_EXISTING = 3, BACKUP_SEMANTICS = 0x02000000;

    private Windows() {}

    /**
     * High CPU priority, and no background throttling when minimised. Not "realtime": that class outranks the Windows
     * threads that service the network card and the mouse, so it makes transfers slower.
     */
    public static void raisePriority() {
        if (!PRESENT) return;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment self = (MemorySegment) function("kernel32", "GetCurrentProcess",
                    FunctionDescriptor.of(ValueLayout.ADDRESS)).invokeExact();
            int raised = (int) function("kernel32", "SetPriorityClass",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)).invokeExact(self, HIGH_PRIORITY_CLASS);
            MemorySegment state = arena.allocateFrom(ValueLayout.JAVA_INT, 1, EXECUTION_SPEED_AND_TIMER, 0);
            int unthrottled = (int) function("kernel32", "SetProcessInformation",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT))
                    .invokeExact(self, PROCESS_POWER_THROTTLING, state, (int) state.byteSize());
            Log.info("High priority: " + (raised != 0) + ", background throttling off: " + (unthrottled != 0));
        } catch (Throwable e) {
            Log.error("Could not raise priority", e);
        }
    }

    /**
     * Opens a file or folder so that nobody can delete, rename or move it until it is closed, and with {@code locked}
     * nobody can write to it either. Null if that is not possible now, such as while something is still writing to it.
     */
    static FolderGuard.Hold hold(java.nio.file.Path path, boolean locked) throws java.io.IOException {
        if (!PRESENT || !java.nio.file.Files.exists(path)) return null;
        try (Arena arena = Arena.ofConfined()) {
            String full = path.toAbsolutePath().toString();
            MemorySegment name = arena.allocateFrom(full.startsWith("\\\\") ? full : "\\\\?\\" + full, java.nio.charset.StandardCharsets.UTF_16LE);
            MemorySegment handle = (MemorySegment) function("kernel32", "CreateFileW", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
                    .invokeExact(name, GENERIC_READ, locked ? SHARE_READ : SHARE_READ_WRITE, MemorySegment.NULL, OPEN_EXISTING, BACKUP_SEMANTICS, MemorySegment.NULL);
            if (handle.address() == -1) return null;
            return () -> close(handle);
        } catch (Throwable e) {
            throw new java.io.IOException(e);
        }
    }

    private static void close(MemorySegment handle) {
        try {
            int closed = (int) function("kernel32", "CloseHandle", FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)).invokeExact(handle);
            if (closed == 0) Log.info("Windows did not close a folder handle");
        } catch (Throwable e) {
            Log.error("Could not close a folder handle", e);
        }
    }

    /** Must always be called from the same thread: Windows ties the request to it. */
    public static void keepAwake(boolean on) {
        if (!PRESENT) return;
        try {
            int previous = (int) function("kernel32", "SetThreadExecutionState",
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)).invokeExact(on ? ES_CONTINUOUS | ES_SYSTEM_REQUIRED : ES_CONTINUOUS);
            if (previous == 0) Log.info("Windows refused the keep-awake request");
        } catch (Throwable e) {
            Log.error("Could not change sleep state", e);
        }
    }

    /** Seconds since the last key press or mouse move, or 0 when unknown. */
    public static long idleSeconds() {
        if (!PRESENT) return 0;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment info = arena.allocateFrom(ValueLayout.JAVA_INT, 8, 0);        // LASTINPUTINFO: its size, then the tick
            int ok = (int) LAST_INPUT.invokeExact(info);
            int now = (int) TICKS.invokeExact();
            return ok == 0 ? 0 : Integer.toUnsignedLong(now - info.getAtIndex(ValueLayout.JAVA_INT, 1)) / 1000;
        } catch (Throwable e) {
            return 0;
        }
    }

    /** Grows whenever something is copied, so the clipboard itself is only read when it changed. */
    public static int clipboardVersion() {
        if (!PRESENT) return 0;
        try {
            return (int) CLIPBOARD_VERSION.invokeExact();
        } catch (Throwable e) {
            return 0;
        }
    }

    /** Encrypts so that only the signed-in Windows user can read it back. */
    public static byte[] protect(byte[] plain) throws java.io.IOException { return dataProtection("CryptProtectData", plain); }

    public static byte[] unprotect(byte[] secret) throws java.io.IOException { return dataProtection("CryptUnprotectData", secret); }

    /** Both calls take and fill a DATA_BLOB: a length, padding, and a pointer to memory that Windows allocates. */
    private static byte[] dataProtection(String name, byte[] input) throws java.io.IOException {
        final int noPrompts = 0x1;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment in = arena.allocate(16, 8), out = arena.allocate(16, 8);
            in.set(ValueLayout.JAVA_INT, 0, input.length);
            in.set(ValueLayout.ADDRESS, 8, arena.allocateFrom(ValueLayout.JAVA_BYTE, input));
            int ok = (int) function("crypt32", name, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS))
                    .invokeExact(in, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, noPrompts, out);
            if (ok == 0) throw new java.io.IOException("Windows refused " + name);
            MemorySegment made = out.get(ValueLayout.ADDRESS, 8);
            byte[] result = made.reinterpret(out.get(ValueLayout.JAVA_INT, 0)).toArray(ValueLayout.JAVA_BYTE);
            MemorySegment left = (MemorySegment) function("kernel32", "LocalFree", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)).invokeExact(made);
            return result;
        } catch (java.io.IOException e) {
            throw e;
        } catch (Throwable e) {
            throw new java.io.IOException(e);
        }
    }

    private static final MethodHandle LAST_INPUT = !PRESENT ? null : function("user32", "GetLastInputInfo",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
    private static final MethodHandle TICKS = !PRESENT ? null : function("kernel32", "GetTickCount", FunctionDescriptor.of(ValueLayout.JAVA_INT));
    private static final MethodHandle CLIPBOARD_VERSION = !PRESENT ? null : function("user32", "GetClipboardSequenceNumber",
            FunctionDescriptor.of(ValueLayout.JAVA_INT));

    private static MethodHandle function(String library, String name, FunctionDescriptor signature) {
        MemorySegment address = SymbolLookup.libraryLookup(library, Arena.global()).findOrThrow(name);
        return Linker.nativeLinker().downcallHandle(address, signature);
    }
}
