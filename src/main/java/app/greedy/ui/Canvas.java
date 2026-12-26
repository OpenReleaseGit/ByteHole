package app.greedy.ui;

import static org.lwjgl.nanovg.NanoVG.*;
import static org.lwjgl.nanovg.NanoVGGL3.*;

import app.greedy.core.Log;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.lwjgl.nanovg.NVGColor;
import org.lwjgl.nanovg.NVGPaint;
import org.lwjgl.system.MemoryUtil;

/** Thin drawing layer over NanoVG: colours are 0xAARRGGBB, positions are in scaled UI units. */
final class Canvas {
    static final String REGULAR = "regular", MEDIUM = "medium", BOLD = "bold", DISPLAY = "display";
    static final int LEFT = NVG_ALIGN_LEFT, CENTER = NVG_ALIGN_CENTER, RIGHT = NVG_ALIGN_RIGHT;

    private final long vg;
    private final NVGColor colorA = NVGColor.create(), colorB = NVGColor.create();
    private final NVGPaint paint = NVGPaint.create();
    private final float[] bounds = new float[4];
    // NanoVG reads font memory for as long as the context lives.
    private final List<ByteBuffer> fonts = new ArrayList<>();

    Canvas() {
        vg = nvgCreate(NVG_ANTIALIAS | NVG_STENCIL_STROKES);
        if (vg == 0) throw new IllegalStateException("Could not start the 2D renderer");
        load(REGULAR, "Barlow-Regular");
        load(MEDIUM, "Barlow-Medium");
        load(BOLD, "Barlow-SemiBold");
        load(DISPLAY, "Michroma");
        loadFallbacks();
    }

    private void load(String name, String file) {
        try (InputStream in = Canvas.class.getResourceAsStream("/fonts/" + file + ".ttf")) {
            if (in == null) throw new IllegalStateException("Missing font " + file);
            register(name, in.readAllBytes(), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read font " + file, e);
        }
    }

    private void register(String name, byte[] bytes, int index) {
        ByteBuffer data = MemoryUtil.memAlloc(bytes.length).put(bytes).flip();
        fonts.add(data);
        if (nvgCreateFontMemAtIndex(vg, name, data, false, index) < 0) throw new IllegalStateException("Bad font " + name);
    }

    /** Torrent names come in every script; borrow the system fonts for glyphs ours lack. */
    private void loadFallbacks() {
        String root = System.getenv("SystemRoot");
        if (root == null) return;
        for (String file : new String[] {"segoeui.ttf", "msyh.ttc", "malgun.ttf", "YuGothM.ttc", "seguisym.ttf"}) {
            Path path = Path.of(root, "Fonts", file);
            if (!Files.exists(path)) continue;
            try {
                register(file, Files.readAllBytes(path), 0);
                for (String base : new String[] {REGULAR, MEDIUM, BOLD}) nvgAddFallbackFont(vg, base, file);
            } catch (IOException | IllegalStateException e) {
                Log.info("Skipping fallback font " + file);
            }
        }
    }

    void begin(float width, float height, float pixelRatio) { nvgBeginFrame(vg, width, height, pixelRatio); }
    void end() { nvgEndFrame(vg); }

    void clip(float x, float y, float w, float h) {
        nvgSave(vg);
        nvgIntersectScissor(vg, x, y, w, h);
    }

    void unclip() { nvgRestore(vg); }

    void rect(float x, float y, float w, float h, float radius, int argb) {
        nvgBeginPath(vg);
        nvgRoundedRect(vg, x, y, w, h, radius);
        nvgFillColor(vg, color(argb, colorA));
        nvgFill(vg);
    }

    void outline(float x, float y, float w, float h, float radius, float thickness, int argb) {
        nvgBeginPath(vg);
        nvgRoundedRect(vg, x + thickness / 2, y + thickness / 2, w - thickness, h - thickness, radius);
        stroke(thickness, argb);
    }

    void gradient(float x, float y, float w, float h, float radius, int from, int to, boolean vertical) {
        nvgLinearGradient(vg, x, y, vertical ? x : x + w, vertical ? y + h : y, color(from, colorA), color(to, colorB), paint);
        nvgBeginPath(vg);
        nvgRoundedRect(vg, x, y, w, h, radius);
        nvgFillPaint(vg, paint);
        nvgFill(vg);
    }

    void circle(float cx, float cy, float r, int argb) {
        nvgBeginPath(vg);
        nvgCircle(vg, cx, cy, r);
        nvgFillColor(vg, color(argb, colorA));
        nvgFill(vg);
    }

    void glow(float cx, float cy, float r, int argb) {
        nvgRadialGradient(vg, cx, cy, 0, r, color(argb, colorA), color(argb & 0xFFFFFF, colorB), paint);
        nvgBeginPath(vg);
        nvgCircle(vg, cx, cy, r);
        nvgFillPaint(vg, paint);
        nvgFill(vg);
    }

    /** Joined line through x,y pairs. */
    void line(float thickness, int argb, float... points) {
        path(points);
        stroke(thickness, argb);
    }

    void shape(int argb, float... points) {
        path(points);
        nvgClosePath(vg);
        nvgFillColor(vg, color(argb, colorA));
        nvgFill(vg);
    }

    /** Fills the area between a curve and a base line, fading downwards. */
    void area(float top, float base, int argb, float... points) {
        path(points);
        nvgLineTo(vg, points[points.length - 2], base);
        nvgLineTo(vg, points[0], base);
        nvgClosePath(vg);
        nvgLinearGradient(vg, 0, top, 0, base, color(argb, colorA), color(argb & 0xFFFFFF, colorB), paint);
        nvgFillPaint(vg, paint);
        nvgFill(vg);
    }

    /** Draws text with its baseline at y and returns its width. */
    float text(String font, float size, float x, float y, int align, int argb, String text) {
        style(font, size, align);
        nvgFillColor(vg, color(argb, colorA));
        nvgText(vg, x, y, text);
        return width(font, size, text);
    }

    float width(String font, float size, String text) {
        style(font, size, LEFT);
        return nvgTextBounds(vg, 0, 0, text, (float[]) null);
    }

    /** Draws wrapped text and returns the height used. */
    float paragraph(String font, float size, float x, float y, float width, int argb, String text) {
        style(font, size, LEFT);
        nvgTextLineHeight(vg, 1.32f);
        nvgFillColor(vg, color(argb, colorA));
        nvgTextBoxBounds(vg, x, y, width, text, bounds);
        nvgTextBox(vg, x, y, width, text);
        return bounds[3] - bounds[1];
    }

    /** Shortens text from the end to fit, never splitting a surrogate pair. */
    String fit(String font, float size, float width, String text) {
        if (width(font, size, text) <= width) return text;
        int low = 0, high = text.length();
        while (low < high) {
            int mid = (low + high + 1) / 2;
            if (width(font, size, text.substring(0, mid) + "…") <= width) low = mid;
            else high = mid - 1;
        }
        if (low > 0 && Character.isHighSurrogate(text.charAt(low - 1))) low--;
        return text.substring(0, low).stripTrailing() + "…";
    }

    private void style(String font, float size, int align) {
        nvgFontFace(vg, font);
        nvgFontSize(vg, size);
        nvgTextLetterSpacing(vg, 0);
        nvgTextAlign(vg, align | NVG_ALIGN_BASELINE);
    }

    private void path(float... points) {
        nvgBeginPath(vg);
        nvgMoveTo(vg, points[0], points[1]);
        for (int i = 2; i < points.length; i += 2) nvgLineTo(vg, points[i], points[i + 1]);
    }

    private void stroke(float thickness, int argb) {
        nvgLineCap(vg, NVG_ROUND);
        nvgLineJoin(vg, NVG_ROUND);
        nvgStrokeWidth(vg, thickness);
        nvgStrokeColor(vg, color(argb, colorA));
        nvgStroke(vg);
    }

    private static NVGColor color(int argb, NVGColor into) {
        return nvgRGBA((byte) (argb >> 16), (byte) (argb >> 8), (byte) argb, (byte) (argb >>> 24), into);
    }
}
