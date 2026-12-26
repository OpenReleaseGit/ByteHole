package app.greedy.ui;

/** Pointer and key state for one frame. */
final class Input {
    float x = -1, y = -1, scroll;
    boolean pressed;
    boolean cursorOnControl;

    boolean over(float bx, float by, float w, float h) {
        return x >= bx && x < bx + w && y >= by && y < by + h;
    }

    /** True when this area was clicked; uses the click up so nothing underneath reacts too. */
    boolean clicked(float bx, float by, float w, float h) {
        if (!over(bx, by, w, h)) return false;
        cursorOnControl = true;
        if (!pressed) return false;
        pressed = false;
        return true;
    }

    void endFrame() {
        pressed = false;
        scroll = 0;
        cursorOnControl = false;
    }
}
