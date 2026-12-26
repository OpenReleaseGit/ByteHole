package app.greedy.win;

import app.greedy.core.Log;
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
    private static final int DWMWA_USE_IMMERSIVE_DARK_MODE = 20, DWMWA_CAPTION_COLOR = 35;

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

    /** Paints the title bar black to match the app. */
    public static void darkTitleBar(long window) {
        if (!PRESENT) return;
        try (Arena arena = Arena.ofConfined()) {
            MethodHandle set = function("dwmapi", "DwmSetWindowAttribute", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
            int dark = (int) set.invokeExact(window, DWMWA_USE_IMMERSIVE_DARK_MODE, arena.allocateFrom(ValueLayout.JAVA_INT, 1), 4);
            int colour = (int) set.invokeExact(window, DWMWA_CAPTION_COLOR, arena.allocateFrom(ValueLayout.JAVA_INT, 0x00060403), 4);
            if (dark != 0 && colour != 0) Log.info("Dark title bar is not supported on this Windows version");
        } catch (Throwable e) {
            Log.error("Could not darken title bar", e);
        }
    }

    private static MethodHandle function(String library, String name, FunctionDescriptor signature) {
        MemorySegment address = SymbolLookup.libraryLookup(library, Arena.global()).findOrThrow(name);
        return Linker.nativeLinker().downcallHandle(address, signature);
    }
}
