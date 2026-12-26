package app.greedy.ui;

import static app.greedy.ui.Canvas.*;

import app.greedy.core.Config;
import app.greedy.core.Format;
import app.greedy.engine.Downloads;
import app.greedy.engine.SessionView;
import app.greedy.engine.TorrentView;
import app.greedy.engine.TorrentView.FileView;
import app.greedy.engine.TorrentView.PeerView;
import app.greedy.engine.TorrentView.Phase;
import app.greedy.engine.Verdict;
import java.util.List;

/** Everything drawn on top of the black hole, and what clicks on it do. */
final class Hud {
    /** Things only the window can do. */
    interface Host {
        void chooseTorrents();
        void pasteMagnet();
        void chooseFolder();
        void openFolder(String path);
        void toggleOverdrive();
        boolean overdriveOn();
        boolean overdriveBusy();
        void disturb();
    }

    private static final int INK = 0xFFF3EEE8, SOFT = 0xFFB4AEB0, DIM = 0xFF85808A, HAIR = 0x1FFFFFFF;
    private static final int HOT = 0xFFFFA45C, HOTTER = 0xFFFFD9AE, COLD = 0xFF9DC2FF, BAD = 0xFFFF7A66;
    private static final int PANEL = 0xD40A090D, RAISED = 0x14FFFFFF, HOVER = 0x24FFFFFF;
    private static final float MARGIN = 28, ROW = 68, DETAIL = 212, FILE_ROW = 26;
    private static final float TOAST_SECONDS = 6;
    private static final float TOP_CLOSED = 0.56f, TOP_OPEN = 0.42f;

    private final Canvas g;
    private final Input in;
    private final Downloads downloads;
    private final Config config;
    private final Host host;

    private String selected;
    private TorrentView removing;
    private boolean deleteFiles, settingsOpen, peersTab;
    private float listScroll, detailScroll;
    private String toast;
    private float toastAge;
    private float topShare = TOP_CLOSED;

    Hud(Canvas canvas, Input input, Downloads downloads, Config config, Host host) {
        this.g = canvas;
        this.in = input;
        this.downloads = downloads;
        this.config = config;
        this.host = host;
    }

    /** Distance from the top where the list starts. It rises to make room while a torrent is open. */
    float listTop(float height) { return Math.round(height * topShare); }

    void say(String message) {
        toast = message;
        toastAge = 0;
    }

    void openSettings(boolean open) { settingsOpen = open; }

    void select(String id) {
        selected = id;
        detailScroll = 0;
        downloads.focus(id);
    }

    // ---- Keyboard ----

    void escape() {
        if (removing != null) removing = null;
        else if (settingsOpen) settingsOpen = false;
        else select(null);
    }

    void togglePause() {
        TorrentView t = selection();
        if (t != null && !modal()) togglePause(t);
    }

    void askRemove() {
        if (!modal()) ask(selection());
    }

    void moveSelection(int by) {
        List<TorrentView> all = downloads.view().torrents();
        if (all.isEmpty() || modal()) return;
        int at = -1;
        for (int i = 0; i < all.size(); i++) if (all.get(i).id().equals(selected)) at = i;
        select(all.get(Math.clamp(at + by, 0, all.size() - 1)).id());
    }

    private boolean modal() { return settingsOpen || removing != null; }

    private TorrentView selection() {
        return downloads.view().torrents().stream().filter(t -> t.id().equals(selected)).findFirst().orElse(null);
    }

    private void ask(TorrentView torrent) {
        removing = torrent;
        deleteFiles = false;
    }

    private void togglePause(TorrentView t) {
        if (t.phase() == Phase.PAUSED || t.phase() == Phase.DONE || t.phase() == Phase.FAILED) downloads.resume(t.id());
        else downloads.pause(t.id());
    }

    // ---- Drawing ----

    void draw(float width, float height, float dt) {
        SessionView session = downloads.view();
        String notice = downloads.pollNotice();
        if (notice != null) say(notice);

        // While a dialog is open, nothing behind it may see the pointer.
        float realX = in.x, realY = in.y;
        boolean realPressed = in.pressed;
        boolean dialogOpen = modal();
        if (dialogOpen) {
            in.x = in.y = -1;
            in.pressed = false;
        }
        TorrentView open = selection();
        topShare += ((open == null ? TOP_CLOSED : TOP_OPEN) - topShare) * Math.min(1, dt * 9);
        float top = listTop(height);
        header(session, width);
        toolbar(session, width, top);
        list(session, open, width, top + 58, height);
        if (in.pressed && in.y < top) host.disturb();
        // A dialog opened by this frame's click waits for the next frame, or the same click would close it.
        if (dialogOpen) {
            in.x = realX;
            in.y = realY;
            in.pressed = realPressed;
            g.rect(0, 0, width, height, 0, 0x99000000);
            if (removing != null) removeDialog(width, height);
            else settings(width, height);
        }
        toast(width, height, dt);
    }

    private void header(SessionView s, float width) {
        g.text(DISPLAY, 13, MARGIN, 40, LEFT, INK, "GREEDY TORRENT");

        boolean measured = s.trueRate() >= 0;
        boolean busy = s.isDownloading();
        String[] big = Format.rate(measured ? s.trueRate() : busy ? s.liveRate() : 0).split(" ");
        float w = g.text(DISPLAY, 52, MARGIN - 3, 116, LEFT, INK, big[0]);
        g.text(DISPLAY, 16, MARGIN + w + 10, 116, LEFT, HOT, big[1]);
        boolean roomy = width > 1040;
        String caption = measured && !roomy ? "True speed, 5 minute average"
                : measured ? "True speed: data kept on disk, averaged over 5 minutes"
                : busy ? "Live speed. True speed appears after 15 seconds" : "Nothing downloading";
        g.text(REGULAR, 14.5f, MARGIN, 142, LEFT, SOFT, caption);
        if (measured) g.text(REGULAR, 14.5f, MARGIN, 162, LEFT, DIM, "Live reading " + Format.rate(s.liveRate()) + (roomy ? ", the number other apps show" : ""));
        if (busy) graph(s, MARGIN, 180, 300, 54);

        float right = width - MARGIN, y = 40;
        y = fact(right, y, count(s.connected(), "peer") + " connected", s.connected() > 0 ? COLD : DIM);
        y = fact(right, y, s.reachable() ? "Port " + s.port() + " open, peers are connecting in"
                : s.portMapped() ? "Port " + s.port() + " opened on router, no one in yet"
                : "Port " + s.port() + " not reached yet", s.reachable() ? COLD : DIM);
        y = fact(right, y, count((int) s.dhtNodes(), "DHT node"), s.dhtNodes() > 0 ? COLD : DIM);
        y = fact(right, y, "Uploading " + Format.rate(s.uploadRate())
                + (s.uploadCap() > 0 ? ", held to " + Format.rate(s.uploadCap()) + (roomy ? " to protect downloads" : "") : ""), s.uploadRate() > 0 ? COLD : DIM);

        boolean on = host.overdriveOn();
        String label = host.overdriveBusy() ? "Waiting for Windows" : on ? "Overdrive on" : "Turn on Overdrive";
        float bw = g.width(BOLD, 15, label) + 50, by = y + 2;
        boolean hover = in.over(right - bw, by, bw, 36);
        g.rect(right - bw, by, bw, 36, 18, on ? 0x33FFA45C : hover ? HOVER : 0xB30A090D);
        g.outline(right - bw, by, bw, 36, 18, 1, on ? HOT : 0x55FFFFFF);
        if (on) g.glow(right - bw + 19, by + 18, 11, 0x88FFA45C);
        bolt(right - bw + 19, by + 18, on ? HOTTER : SOFT);
        g.text(BOLD, 15, right - bw + 34, by + 23, LEFT, on ? HOTTER : INK, label);
        if (in.clicked(right - bw, by, bw, 36)) settingsOpen = true;
    }

    private float fact(float right, float y, String text, int dot) {
        float w = g.width(REGULAR, 14.5f, text);
        g.text(REGULAR, 14.5f, right, y, RIGHT, SOFT, text);
        g.circle(right - w - 12, y - 5, 3, dot);
        return y + 22;
    }

    private void graph(SessionView s, float x, float y, float w, float h) {
        float[] h0 = s.history();
        if (h0.length < 2) return;
        float peak = 1;
        for (float v : h0) peak = Math.max(peak, v);
        float[] points = new float[h0.length * 2];
        for (int i = 0; i < h0.length; i++) {
            points[i * 2] = x + w * i / (h0.length - 1);
            points[i * 2 + 1] = y + h - h * 0.92f * h0[i] / peak;
        }
        g.area(y, y + h, 0x44FFA45C, points);
        g.line(1.5f, HOT, points);
        if (s.trueRate() >= 0) {
            float level = y + h - h * 0.92f * (float) Math.min(1, s.trueRate() / peak);
            g.line(1, 0xCCF3EEE8, x, level, x + w, level);
        }
        g.text(REGULAR, 12.5f, x, y + h + 16, LEFT, DIM, "Last 3 minutes, peak " + Format.rate(peak));
    }

    private void toolbar(SessionView s, float width, float y) {
        float x = MARGIN;
        x += button(x, y, "Add torrent file", true) + 10;
        if (hit) host.chooseTorrents();
        x += button(x, y, "Paste magnet link", false) + 10;
        if (hit) host.pasteMagnet();
        float w = g.width(BOLD, 15, "Settings") + 32;
        button(width - MARGIN - w, y, "Settings", false);
        if (hit) settingsOpen = true;
        float space = width - MARGIN - w - x - 16;
        String folder = g.fit(REGULAR, 14, space, "Saving to " + config.downloadDir());
        if (space > 120) g.text(REGULAR, 14, width - MARGIN - w - 16, y + 24, RIGHT, DIM, folder);
    }

    /** Set by the last button drawn. */
    private boolean hit;

    private float button(float x, float y, String label, boolean primary) {
        float w = g.width(BOLD, 15, label) + 32;
        boolean hover = in.over(x, y, w, 38);
        if (primary) g.rect(x, y, w, 38, 6, hover ? HOTTER : HOT);
        else {
            g.rect(x, y, w, 38, 6, hover ? 0xE6222026 : 0xCC121015);
            g.outline(x, y, w, 38, 6, 1, 0x3DFFFFFF);
        }
        g.text(BOLD, 15, x + 16, y + 24, LEFT, primary ? 0xFF1A0D04 : INK, label);
        hit = in.clicked(x, y, w, 38);
        return w;
    }

    private void list(SessionView s, TorrentView open, float width, float top, float height) {
        List<TorrentView> all = s.torrents();
        float x = MARGIN, w = width - MARGIN * 2, viewHeight = height - top - 20;
        if (all.isEmpty()) {
            g.text(DISPLAY, 19, width / 2, top + viewHeight * 0.42f, CENTER, INK, "Feed the hole");
            g.text(REGULAR, 16, width / 2, top + viewHeight * 0.42f + 28, CENTER, SOFT,
                    "Drop a .torrent file anywhere here, or copy a magnet link and press Ctrl+V.");
            return;
        }
        float total = 0;
        for (TorrentView t : all) total += rowHeight(t);
        boolean overDetail = false;
        float y = top - listScroll;
        g.clip(x, top, w, viewHeight);
        boolean inside = in.over(x, top, w, viewHeight);
        float savedY = in.y;
        if (!inside) in.y = -1;
        for (TorrentView t : all) {
            float h = rowHeight(t);
            if (y + h > top && y < top + viewHeight) {
                boolean isOpen = t.id().equals(selected);
                if (isOpen) overDetail = in.over(x, y + ROW, w, DETAIL);
                row(t, x, y, w, h - 8, isOpen);
            }
            y += h;
        }
        in.y = savedY;
        g.unclip();
        float room = Math.max(0, total - viewHeight);
        if (inside && in.scroll != 0) {
            boolean detailTakes = overDetail && open != null && detailRoom(open) > 0
                    && !(in.scroll < 0 ? detailScroll >= detailRoom(open) : detailScroll <= 0);
            if (detailTakes) detailScroll = Math.clamp(detailScroll - in.scroll * 52, 0, detailRoom(open));
            else listScroll -= in.scroll * 52;
        }
        listScroll = Math.clamp(listScroll, 0, room);
        if (room > 0) {
            float bar = Math.max(30, viewHeight * viewHeight / total);
            g.rect(width - 14, top + (viewHeight - bar) * listScroll / room, 4, bar, 2, 0x44FFFFFF);
        }
    }

    private float rowHeight(TorrentView t) { return ROW + 8 + (t.id().equals(selected) ? DETAIL : 0); }

    private void row(TorrentView t, float x, float y, float w, float h, boolean open) {
        boolean hover = in.over(x, y, w, ROW);
        g.rect(x, y, w, h, 8, PANEL);
        if (hover && !open) g.rect(x, y, w, h, 8, 0x0DFFFFFF);
        g.outline(x, y, w, h, 8, 1, open ? 0x3DFFFFFF : HAIR);

        // Buttons first: they take the click before the row does.
        float right = x + w - 14;
        boolean idle = t.phase() == Phase.PAUSED || t.phase() == Phase.DONE || t.phase() == Phase.FAILED;
        if (icon(right - 30, y + 17, () -> cross(right - 15, y + 32))) ask(t);
        if (icon(right - 66, y + 17, () -> { if (idle) play(right - 51, y + 32); else pause(right - 51, y + 32); })) togglePause(t);

        float columns = right - 88;
        boolean downloading = t.isActiveDownload();
        columns = figure(columns, y, 92, t.connected() + "", "peers");
        if (w > 760) columns = figure(columns, y, 112, downloading && t.averageRate() >= 0 ? Format.rate(t.averageRate()) : "–", "since start");
        columns = figure(columns, y, 116, downloading ? t.trueRate() >= 0 ? Format.rate(t.trueRate()) : Format.rate(t.liveRate())
                : t.phase() == Phase.SEEDING ? Format.rate(t.uploadRate()) : "–",
                t.phase() == Phase.SEEDING ? "upload" : t.trueRate() >= 0 || !downloading ? "true speed" : "live speed");

        float room = columns - x - 34;
        g.text(MEDIUM, 17, x + 18, y + 27, LEFT, INK, g.fit(MEDIUM, 17, room, t.name()));
        g.text(REGULAR, 14, x + 18, y + 47, LEFT, t.phase() == Phase.FAILED ? BAD : SOFT, g.fit(REGULAR, 14, room, summary(t)));

        float bar = w - 36, filled = bar * Math.clamp(t.progress(), 0f, 1f);
        g.rect(x + 18, y + ROW - 9, bar, 3, 1.5f, 0x26FFFFFF);
        if (filled > 1) {
            boolean cold = t.phase() == Phase.SEEDING || t.phase() == Phase.DONE;
            int to = cold ? COLD : idle ? DIM : HOTTER, from = cold ? 0xFF5B7FC4 : idle ? DIM : 0xFFC4501A;
            g.gradient(x + 18, y + ROW - 9, filled, 3, 1.5f, from, to, false);
            if (downloading) g.glow(x + 18 + filled, y + ROW - 7.5f, 9, 0xAAFFD9AE);
        }
        if (open) detail(t, x + 18, y + ROW + 6, w - 36);
        if (in.clicked(x, y, w, ROW)) select(open ? null : t.id());
    }

    private static String summary(TorrentView t) {
        String done = t.wanted() > 0 ? Format.size(t.done()) + " of " + Format.size(t.wanted()) : "";
        return switch (t.phase()) {
            case FAILED -> t.phase().label + ": " + t.error();
            case METADATA, CHECKING -> t.phase().label + (done.isEmpty() ? "" : ", " + done);
            case DOWNLOADING -> {
                boolean measured = t.trueRate() >= 0;
                long left = measured ? t.secondsLeft() : t.liveSecondsLeft();
                String percent = String.format(java.util.Locale.ROOT, "%.1f%%", Math.floor(t.progress() * 1000) / 10);
                yield percent + ", " + done + (left >= 0 ? ", " + Format.duration(left) + " left at " + (measured ? "true" : "live") + " speed" : ", no time estimate: nothing is arriving");
            }
            case SEEDING, DONE -> t.phase().label + ", " + Format.size(t.wanted());
            case PAUSED -> t.phase().label + ", " + done;
        };
    }

    private float figure(float right, float y, float width, String value, String label) {
        g.text(BOLD, 16.5f, right, y + 27, RIGHT, INK, value);
        g.text(REGULAR, 13, right, y + 47, RIGHT, DIM, label);
        return right - width;
    }

    // ---- Expanded torrent ----

    private void detail(TorrentView t, float x, float y, float w) {
        float left = Math.min(360, w * 0.40f);
        float ty = y + 18;
        Verdict v = t.verdict();
        if (v != null) {
            int tone = switch (v.level()) { case GOOD -> COLD; case WAITING -> SOFT; case LIMITED -> HOT; case BLOCKED -> BAD; };
            g.text(BOLD, 16, x, ty, LEFT, tone, v.headline());
            ty += 22 + g.paragraph(REGULAR, 14, x, ty + 21, left - 16, SOFT, v.detail());
        } else {
            g.text(BOLD, 16, x, ty, LEFT, INK, t.phase().label);
            ty += 14;
        }
        ty += 14;
        if (t.isActiveDownload()) {
            ty = pair(x, ty, left - 16, "Live reading", Format.rate(t.liveRate()));
            ty = pair(x, ty, left - 16, "Time downloading", Format.duration(t.activeSeconds()));
        }
        pair(x, ty, left - 16, "Received and thrown away", Format.size(t.wasted()));

        float by = y + DETAIL - 52;
        float bx = x + link(x, by, "Open folder") + 18;
        if (hit) host.openFolder(t.saveDir());
        link(bx, by, "Recheck files");
        if (hit) {
            downloads.recheck(t.id());
            say("Checking every piece of " + t.name() + ".");
        }

        float px = x + left + 12, pw = w - left - 12;
        g.line(1, HAIR, px - 14, y, px - 14, y + DETAIL - 40);
        float tab = px + tab(px, y + 18, "Files", !peersTab) + 22;
        if (hit) { peersTab = false; detailScroll = 0; }
        tab(tab, y + 18, "Peers", peersTab);
        if (hit) { peersTab = true; detailScroll = 0; }

        float listY = y + 32, listH = DETAIL - 72;
        detailScroll = Math.clamp(detailScroll, 0, detailRoom(t));
        g.clip(px, listY, pw, listH);
        boolean inside = in.over(px, listY, pw, listH);
        int count = peersTab ? t.peers().size() : t.files().size();
        if (count == 0) {
            g.text(REGULAR, 14, px, listY + 20, LEFT, DIM, peersTab ? "Nobody connected yet." : "The file list has not arrived yet.");
        }
        for (int i = (int) (detailScroll / FILE_ROW); i < count; i++) {
            float ry = listY + i * FILE_ROW - detailScroll;
            if (ry > listY + listH) break;
            if (peersTab) peer(t.peers().get(i), px, ry, pw);
            else file(t, t.files().get(i), px, ry, pw, inside);
        }
        g.unclip();
    }

    private float detailRoom(TorrentView t) {
        int count = peersTab ? t.peers().size() : t.files().size();
        return Math.max(0, count * FILE_ROW - (DETAIL - 72));
    }

    private void file(TorrentView t, FileView f, float x, float y, float w, boolean inside) {
        boolean hover = inside && in.over(x, y, w, FILE_ROW);
        if (hover) g.rect(x, y, w, FILE_ROW, 4, RAISED);
        checkbox(x + 4, y + 5, f.wanted());
        String size = Format.size(f.size());
        String percent = f.size() == 0 ? "100%" : f.done() * 100 / f.size() + "%";
        g.text(REGULAR, 14, x + w - 8, y + 18, RIGHT, DIM, size);
        g.text(REGULAR, 14, x + w - 84, y + 18, RIGHT, f.done() >= f.size() ? COLD : SOFT, f.wanted() || f.done() > 0 ? percent : "skipped");
        // Drop the torrent's own top folder: it is the same on every line.
        String name = f.name().replace('\\', '/');
        if (name.startsWith(t.name() + "/")) name = name.substring(t.name().length() + 1);
        g.text(REGULAR, 14, x + 28, y + 18, LEFT, f.wanted() ? INK : DIM, g.fit(REGULAR, 14, w - 180, name));
        if (inside && in.clicked(x, y, w, FILE_ROW)) downloads.setFileWanted(t.id(), f.index(), !f.wanted());
    }

    private void peer(PeerView p, float x, float y, float w) {
        g.circle(x + 8, y + 13, 3, p.offering() ? COLD : DIM);
        g.text(REGULAR, 14, x + 20, y + 18, LEFT, p.offering() ? INK : DIM, g.fit(REGULAR, 14, 190, p.address()));
        String client = p.client() == null || p.client().isBlank() ? "Unknown app" : p.client();
        if (w > 440) g.text(REGULAR, 14, x + 222, y + 18, LEFT, DIM, g.fit(REGULAR, 14, w - 400, client));
        g.text(REGULAR, 14, x + w - 84, y + 18, RIGHT, DIM, p.progress() >= 1 ? "seed" : Math.round(p.progress() * 100) + "%");
        g.text(REGULAR, 14, x + w - 8, y + 18, RIGHT, p.down() > 0 ? HOTTER : DIM, p.down() > 0 ? Format.rate(p.down()) : p.offering() ? "idle" : "waiting");
    }

    private float pair(float x, float y, float w, String name, String value) {
        g.text(REGULAR, 14, x, y, LEFT, DIM, name);
        g.text(MEDIUM, 14, x + w, y, RIGHT, INK, value);
        return y + 21;
    }

    private float link(float x, float y, String label) {
        float w = g.width(MEDIUM, 14.5f, label);
        boolean hover = in.over(x - 4, y - 6, w + 8, 28);
        g.text(MEDIUM, 14.5f, x, y + 12, LEFT, hover ? HOTTER : HOT, label);
        hit = in.clicked(x - 4, y - 6, w + 8, 28);
        return w;
    }

    private float tab(float x, float y, String label, boolean active) {
        float w = g.text(BOLD, 14.5f, x, y, LEFT, active ? INK : DIM, label);
        if (active) g.rect(x, y + 6, w, 2, 1, HOT);
        hit = in.clicked(x - 6, y - 18, w + 12, 28);
        return w;
    }

    // ---- Dialogs ----

    private void removeDialog(float width, float height) {
        float w = 440, h = 214, x = (width - w) / 2, y = (height - h) / 2;
        panel(x, y, w, h);
        g.text(BOLD, 19, x + 24, y + 38, LEFT, INK, "Remove this torrent?");
        g.text(REGULAR, 15, x + 24, y + 64, LEFT, SOFT, g.fit(REGULAR, 15, w - 48, removing.name()));
        checkbox(x + 24, y + 92, deleteFiles);
        g.text(REGULAR, 15, x + 50, y + 105, LEFT, deleteFiles ? BAD : INK, "Also delete the downloaded files for good");
        if (in.clicked(x + 20, y + 84, w - 40, 32)) deleteFiles = !deleteFiles;
        String label = deleteFiles ? "Remove and delete files" : "Remove from list";
        float bw = g.width(BOLD, 15, label) + 32;
        button(x + w - 24 - bw, y + h - 58, label, true);
        if (hit) {
            if (removing.id().equals(selected)) select(null);
            downloads.remove(removing.id(), deleteFiles);
            removing = null;
            return;
        }
        float cw = g.width(BOLD, 15, "Keep it") + 32;
        button(x + w - 34 - bw - cw, y + h - 58, "Keep it", false);
        if (hit || (in.pressed && !in.over(x, y, w, h))) removing = null;
    }

    private void settings(float width, float height) {
        float w = 520, h = Math.min(552, height - 24), x = (width - w) / 2, y = (height - h) / 2, inner = w - 56;
        panel(x, y, w, h);
        float cx = x + 28, cy = y + 42;
        g.text(BOLD, 19, cx, cy, LEFT, INK, "Settings");
        cy += 32;
        g.text(REGULAR, 14, cx, cy, LEFT, DIM, "Save downloads to");
        cy += 22;
        g.text(MEDIUM, 15, cx, cy, LEFT, INK, g.fit(MEDIUM, 15, inner - 90, config.downloadDir().toString()));
        float lw = g.width(MEDIUM, 14.5f, "Change");
        link(x + w - 28 - lw, cy - 12, "Change");
        if (hit) host.chooseFolder();
        cy += 16;
        cy = toggle(cx, cy, inner, "Keep the PC awake while downloading", "The screen can still turn off.", config.keepAwake());
        if (hit) config.keepAwake(!config.keepAwake());
        cy = toggle(cx, cy, inner, "Protect downloads from uploads", "Trims uploads when they start slowing your line.", config.guardUplink());
        if (hit) config.guardUplink(!config.guardUplink());
        cy = toggle(cx, cy, inner, "Ask extra public trackers", "Finds more peers. Never used on private torrents.", config.extraTrackers());
        if (hit) config.extraTrackers(!config.extraTrackers());
        cy = toggle(cx, cy, inner, "Keep sharing when finished", "Other people's downloads depend on it.", config.seedAfter());
        if (hit) config.seedAfter(!config.seedAfter());

        cy += 8;
        g.line(1, HAIR, cx, cy, cx + inner, cy);
        cy += 32;
        boolean on = host.overdriveOn();
        g.text(DISPLAY, 14, cx, cy, LEFT, on ? HOTTER : INK, on ? "OVERDRIVE IS ON" : "OVERDRIVE");
        cy += 12;
        cy += 10 + g.paragraph(REGULAR, 14, cx, cy + 12, inner, SOFT,
                "Tunes Windows itself: lets peers connect in through the firewall, opens up the TCP receive window, spreads network work across CPU cores, "
                        + "lifts the media playback throttle and keeps Wi-Fi at full power. Your current values are saved first and one click puts them back.");
        String label = host.overdriveBusy() ? "Waiting for Windows" : on ? "Undo Overdrive" : "Turn on Overdrive";
        button(cx, cy + 14, label, !on);
        if (hit && !host.overdriveBusy()) host.toggleOverdrive();
        float dw = g.width(BOLD, 15, "Done") + 32;
        button(x + w - 28 - dw, cy + 14, "Done", false);
        if (hit || (in.pressed && !in.over(x, y, w, h))) settingsOpen = false;
    }

    private void panel(float x, float y, float w, float h) {
        g.rect(x, y, w, h, 10, 0xF5100E13);
        g.outline(x, y, w, h, 10, 1, 0x33FFFFFF);
    }

    private float toggle(float x, float y, float w, String title, String detail, boolean on) {
        g.text(MEDIUM, 15, x, y + 26, LEFT, INK, title);
        g.text(REGULAR, 13.5f, x, y + 44, LEFT, DIM, detail);
        float sx = x + w - 42, sy = y + 18;
        g.rect(sx, sy, 42, 22, 11, on ? HOT : 0x33FFFFFF);
        g.circle(sx + (on ? 31 : 11), sy + 11, 8, on ? 0xFF1A0D04 : SOFT);
        hit = in.clicked(x, y + 8, w, 44);
        return y + 52;
    }

    private void toast(float width, float height, float dt) {
        if (toast == null) return;
        toastAge += dt;
        if (toastAge > TOAST_SECONDS) {
            toast = null;
            return;
        }
        String text = g.fit(MEDIUM, 15, width - 120, toast);
        float w = g.width(MEDIUM, 15, text) + 40, x = (width - w) / 2, y = height - 66;
        g.rect(x, y, w, 42, 21, 0xF21A171D);
        g.outline(x, y, w, 42, 21, 1, 0x55FFA45C);
        g.text(MEDIUM, 15, x + 20, y + 26, LEFT, INK, text);
    }

    // ---- Icons ----

    private boolean icon(float x, float y, Runnable glyph) {
        if (in.over(x, y, 30, 30)) g.rect(x, y, 30, 30, 6, HOVER);
        glyph.run();
        return in.clicked(x, y, 30, 30);
    }

    private void checkbox(float x, float y, boolean on) {
        if (on) {
            g.rect(x, y, 16, 16, 4, HOT);
            g.line(2, 0xFF1A0D04, x + 4, y + 8.5f, x + 7, y + 11.5f, x + 12, y + 5);
        } else {
            g.outline(x, y, 16, 16, 4, 1.2f, DIM);
        }
    }

    private void cross(float cx, float cy) {
        g.line(1.7f, SOFT, cx - 5, cy - 5, cx + 5, cy + 5);
        g.line(1.7f, SOFT, cx + 5, cy - 5, cx - 5, cy + 5);
    }

    private void pause(float cx, float cy) {
        g.rect(cx - 5, cy - 6, 3.4f, 12, 1, SOFT);
        g.rect(cx + 1.6f, cy - 6, 3.4f, 12, 1, SOFT);
    }

    private void play(float cx, float cy) {
        g.shape(SOFT, cx - 4, cy - 6.5f, cx + 7, cy, cx - 4, cy + 6.5f);
    }

    private void bolt(float cx, float cy, int color) {
        g.shape(color, cx + 1.5f, cy - 8, cx - 5, cy + 1.5f, cx - 0.5f, cy + 1.5f, cx - 1.5f, cy + 8, cx + 5, cy - 1.5f, cx + 0.5f, cy - 1.5f);
    }

    private static String count(int n, String noun) {
        return String.format(java.util.Locale.ROOT, "%,d %s%s", n, noun, n == 1 ? "" : "s");
    }
}
