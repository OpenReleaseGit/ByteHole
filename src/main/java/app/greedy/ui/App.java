package app.greedy.ui;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL33C.*;

import app.greedy.core.Config;
import app.greedy.core.Home;
import app.greedy.core.Log;
import app.greedy.engine.Downloads;
import app.greedy.engine.SessionView;
import app.greedy.win.Overdrive;
import app.greedy.win.Windows;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.lwjgl.PointerBuffer;
import org.lwjgl.glfw.GLFWDropCallback;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.glfw.GLFWImage;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

/** The window: owns the main loop, turns system events into {@link Input}, and hosts the scene and the interface. */
public final class App implements AutoCloseable, Hud.Host {
    private static final double FRAME_SECONDS = 1 / 60.0, BACKGROUND_FRAME_SECONDS = 1 / 15.0, HIDDEN_FRAME_SECONDS = 0.5;

    private final Downloads downloads;
    private final Config config;
    private final Home home;
    private final Overdrive overdrive;
    private final Queue<Runnable> fromOtherThreads = new ConcurrentLinkedQueue<>();
    private final Input input = new Input();

    private final long window;
    private final long handCursor, arrowCursor;
    private final BlackHole hole;
    private final Canvas canvas;
    private final Hud hud;

    private int width, height;
    private float uiScale = 1;
    private boolean awake;
    private double lastInboxCheck;

    public App(Downloads downloads, Config config, Home home, boolean visible) {
        this.downloads = downloads;
        this.config = config;
        this.home = home;
        this.overdrive = new Overdrive(home.data());

        GLFWErrorCallback.create((code, text) -> Log.info("GLFW " + code + ": " + GLFWErrorCallback.getDescription(text))).set();
        if (!glfwInit()) throw new IllegalStateException("Could not start the window system");
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
        glfwWindowHint(GLFW_STENCIL_BITS, 8);
        glfwWindowHint(GLFW_SCALE_TO_MONITOR, GLFW_TRUE);
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        window = glfwCreateWindow(1240, 820, "Greedy Torrent", 0, 0);
        if (window == 0) throw new IllegalStateException("This PC's graphics driver does not support OpenGL 3.3. Updating the driver usually fixes this.");
        glfwSetWindowSizeLimits(window, 860, 620, GLFW_DONT_CARE, GLFW_DONT_CARE);
        glfwMakeContextCurrent(window);
        GL.createCapabilities();
        glfwSwapInterval(1);
        Log.info("Graphics: " + glGetString(GL_RENDERER) + ", OpenGL " + glGetString(GL_VERSION));

        handCursor = glfwCreateStandardCursor(GLFW_POINTING_HAND_CURSOR);
        arrowCursor = glfwCreateStandardCursor(GLFW_ARROW_CURSOR);
        hole = new BlackHole();
        canvas = new Canvas();
        hud = new Hud(canvas, input, downloads, config, this);
        listen();
        setIcon();
        if (visible) {
            centre();
            if (Windows.PRESENT) Windows.darkTitleBar(GLFWNativeWin32.glfwGetWin32Window(window));
            glfwShowWindow(window);
        }
    }

    public void run() {
        double last = glfwGetTime();
        while (!glfwWindowShouldClose(window)) {
            double now = glfwGetTime();
            boolean hidden = glfwGetWindowAttrib(window, GLFW_ICONIFIED) == GLFW_TRUE;
            boolean focused = glfwGetWindowAttrib(window, GLFW_FOCUSED) == GLFW_TRUE;
            if (!hidden) {
                frame((float) Math.min(now - last, 0.1));
                glfwSwapBuffers(window);
            }
            last = now;
            housekeeping(now);
            // The show costs power and CPU that downloads could use, so it slows down whenever nobody is watching.
            double wait = (hidden ? HIDDEN_FRAME_SECONDS : focused ? FRAME_SECONDS : BACKGROUND_FRAME_SECONDS) - (glfwGetTime() - now);
            if (wait > 0.001 && (hidden || !focused)) glfwWaitEventsTimeout(wait);
            else glfwPollEvents();
        }
    }

    /** Draws one frame into the back buffer. */
    void frame(float dt) {
        measureWindow();
        SessionView session = downloads.view();
        float w = width / uiScale, h = height / uiScale;
        float listTop = hud.listTop(h);
        hole.update(dt, session, input.x < 0 ? 0 : input.x / w * 2 - 1, input.y < 0 ? 0 : input.y / h * 2 - 1);
        hole.draw(width, height, 0.52f, 1 - listTop / h * 0.50f, 1 - listTop / h, session);
        canvas.begin(w, h, uiScale);
        hud.draw(w, h, dt);
        canvas.end();
        glfwSetCursor(window, input.cursorOnControl ? handCursor : arrowCursor);
        input.endFrame();
    }

    private void housekeeping(double now) {
        for (Runnable task; (task = fromOtherThreads.poll()) != null; ) task.run();
        boolean wanted = config.keepAwake() && downloads.view().isDownloading();
        if (wanted != awake) {
            awake = wanted;
            Windows.keepAwake(wanted);
        }
        if (now - lastInboxCheck > 0.5) {
            lastInboxCheck = now;
            checkInbox();
        }
    }

    /** Picks up torrents handed over by a second launch of the app. */
    private void checkInbox() {
        try (DirectoryStream<Path> notes = Files.newDirectoryStream(home.inbox(), "*.open")) {
            for (Path note : notes) {
                List<String> items = Files.readAllLines(note);
                Files.delete(note);
                items.forEach(this::add);
                glfwRestoreWindow(window);
                glfwRequestWindowAttention(window);
                glfwFocusWindow(window);
            }
        } catch (IOException e) {
            Log.error("Could not read inbox", e);
        }
    }

    /** Adds a magnet link or the path of a torrent file. */
    public void add(String item) {
        String text = item.strip();
        if (text.regionMatches(true, 0, "magnet:", 0, 7)) {
            downloads.addMagnet(text);
        } else if (text.toLowerCase(java.util.Locale.ROOT).endsWith(".torrent")) {
            downloads.addFile(Path.of(text));
        } else {
            if (!text.isEmpty()) hud.say("That is not a torrent file or a magnet link.");
            return;
        }
        hole.wave();
    }

    // ---- Hud.Host ----

    @Override
    public void chooseTorrents() {
        dialog(() -> {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                PointerBuffer filter = stack.pointers(stack.UTF8("*.torrent"));
                return TinyFileDialogs.tinyfd_openFileDialog("Add torrent files", "", filter, "Torrent files", true);
            }
        }, picked -> { for (String file : picked.split("\\|")) add(file); });
    }

    @Override
    public void chooseFolder() {
        String current = config.downloadDir().toString();
        dialog(() -> TinyFileDialogs.tinyfd_selectFolderDialog("Save downloads to", current), picked -> config.downloadDir(Path.of(picked)));
    }

    private void dialog(java.util.function.Supplier<String> show, java.util.function.Consumer<String> use) {
        Thread thread = new Thread(() -> {
            String picked = show.get();
            if (picked != null && !picked.isBlank()) {
                fromOtherThreads.add(() -> use.accept(picked));
                glfwPostEmptyEvent();
            }
        }, "dialog");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void pasteMagnet() {
        String text = glfwGetClipboardString(window);
        if (text == null || text.isBlank()) hud.say("Copy a magnet link first, then paste it here.");
        else text.lines().filter(line -> !line.isBlank()).limit(50).forEach(this::add);
    }

    @Override
    public void openFolder(String path) {
        try {
            new ProcessBuilder(Windows.PRESENT ? "explorer.exe" : "xdg-open", path).start();
        } catch (IOException e) {
            Log.error("Could not open " + path, e);
            hud.say("Could not open " + path);
        }
    }

    @Override
    public void toggleOverdrive() {
        overdrive.run(!overdrive.isApplied(), message -> fromOtherThreads.add(() -> hud.say(message)));
    }

    @Override
    public boolean overdriveOn() { return overdrive.isApplied(); }

    @Override
    public boolean overdriveBusy() { return overdrive.isBusy(); }

    @Override
    public void disturb() { hole.wave(); }

    // ---- Window plumbing ----

    private void listen() {
        glfwSetCursorPosCallback(window, (w, x, y) -> {
            int[] windowWidth = new int[1];
            glfwGetWindowSize(window, windowWidth, null);
            float pixels = windowWidth[0] > 0 ? (float) width / windowWidth[0] : 1;
            input.x = (float) x * pixels / uiScale;
            input.y = (float) y * pixels / uiScale;
        });
        glfwSetCursorEnterCallback(window, (w, inside) -> { if (!inside) input.x = input.y = -1; });
        glfwSetMouseButtonCallback(window, (w, button, action, mods) -> {
            if (button == GLFW_MOUSE_BUTTON_LEFT && action == GLFW_PRESS) input.pressed = true;
        });
        glfwSetScrollCallback(window, (w, dx, dy) -> input.scroll += (float) dy);
        glfwSetDropCallback(window, (w, count, names) -> {
            for (int i = 0; i < count; i++) add(GLFWDropCallback.getName(names, i));
        });
        glfwSetKeyCallback(window, (w, key, code, action, mods) -> {
            if (action == GLFW_RELEASE) return;
            boolean ctrl = (mods & GLFW_MOD_CONTROL) != 0;
            switch (key) {
                case GLFW_KEY_V -> { if (ctrl) pasteMagnet(); }
                case GLFW_KEY_O -> { if (ctrl) chooseTorrents(); }
                case GLFW_KEY_ESCAPE -> hud.escape();
                case GLFW_KEY_SPACE -> hud.togglePause();
                case GLFW_KEY_DELETE -> hud.askRemove();
                case GLFW_KEY_DOWN -> hud.moveSelection(1);
                case GLFW_KEY_UP -> hud.moveSelection(-1);
                default -> { }
            }
        });
    }

    private void measureWindow() {
        int[] w = new int[1], h = new int[1];
        float[] scale = new float[1];
        glfwGetFramebufferSize(window, w, h);
        glfwGetWindowContentScale(window, scale, null);
        width = Math.max(w[0], 1);
        height = Math.max(h[0], 1);
        uiScale = Math.max(scale[0], 0.5f);
    }

    private void centre() {
        GLFWVidMode screen = glfwGetVideoMode(glfwGetPrimaryMonitor());
        int[] w = new int[1], h = new int[1];
        glfwGetWindowSize(window, w, h);
        if (screen != null) glfwSetWindowPos(window, Math.max(0, (screen.width() - w[0]) / 2), Math.max(32, (screen.height() - h[0]) / 2));
    }

    private void setIcon() {
        int size = 64;
        ByteBuffer pixels = MemoryUtil.memAlloc(size * size * 4);
        Icon.paint(size, pixels);
        try (GLFWImage.Buffer images = GLFWImage.malloc(1)) {
            images.get(0).set(size, size, pixels);
            glfwSetWindowIcon(window, images);
        } finally {
            MemoryUtil.memFree(pixels);
        }
    }

    BlackHole hole() { return hole; }
    Hud hud() { return hud; }
    Input input() { return input; }
    long window() { return window; }

    @Override
    public void close() {
        if (awake) Windows.keepAwake(false);
        glfwDestroyWindow(window);
        glfwTerminate();
    }
}
