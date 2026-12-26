package app.greedy.ui;

import static org.lwjgl.opengl.GL33C.*;

import app.greedy.engine.SessionView;
import app.greedy.engine.TorrentView;
import app.greedy.engine.TorrentView.PeerView;
import java.util.Arrays;

/**
 * The scene behind the interface. It is driven by the session: download speed feeds the disc, every connected peer is a
 * stream of matter falling in, and verified data sends out a gravitational wave.
 */
final class BlackHole {
    private static final int WAVES = 4;
    private static final int GRID_LINES = 41, GRID_POINTS = 121;
    private static final float GRID_REACH = 30;
    private static final int MAX_PEERS = 300, PER_PEER = 4, FLOATS = 6;
    private static final float DISTANCE = 21;
    private static final double GPU_BUDGET_MS = 7;

    private final Shader hole = new Shader("quad.vert", "hole.frag");
    private final Shader blur = new Shader("quad.vert", "blur.frag");
    private final Shader compose = new Shader("quad.vert", "compose.frag");
    private final Shader grid = new Shader("grid.vert", "grid.frag");
    private final Shader peers = new Shader("peers.vert", "peers.frag");
    private final Target scene = new Target(), nearA = new Target(), nearB = new Target(), farA = new Target(), farB = new Target();
    private final int emptyVao = glGenVertexArrays(), gridVao = glGenVertexArrays(), peerVao = glGenVertexArrays();
    private final int peerBuffer = glGenBuffers();
    private final int[] timers = new int[3];
    private final float[] waveAge = new float[WAVES];
    private final float[] peerData = new float[MAX_PEERS * PER_PEER * FLOATS];

    private float scale = 0.6f;
    private double gpuMs = GPU_BUDGET_MS;
    private long frame;
    private float time, spin, feed, sinceWave;
    private float yaw = 0.5f, lookX, lookY;
    private long lastPieces = -1;

    BlackHole() {
        Arrays.fill(waveAge, -1);
        glGenQueries(timers);
        buildGrid();
        glBindVertexArray(peerVao);
        glBindBuffer(GL_ARRAY_BUFFER, peerBuffer);
        glBufferData(GL_ARRAY_BUFFER, (long) peerData.length * Float.BYTES, GL_STREAM_DRAW);
        glVertexAttribPointer(0, 4, GL_FLOAT, false, FLOATS * Float.BYTES, 0);
        glVertexAttribPointer(1, 2, GL_FLOAT, false, FLOATS * Float.BYTES, 4L * Float.BYTES);
        glEnableVertexAttribArray(0);
        glEnableVertexAttribArray(1);
        glEnable(GL_PROGRAM_POINT_SIZE);
    }

    private void buildGrid() {
        float[] points = new float[GRID_LINES * GRID_POINTS * 2 * 2];
        int n = 0;
        for (int axis = 0; axis < 2; axis++) {
            for (int line = 0; line < GRID_LINES; line++) {
                float fixed = GRID_REACH * (2f * line / (GRID_LINES - 1) - 1);
                for (int p = 0; p < GRID_POINTS; p++) {
                    float along = GRID_REACH * (2f * p / (GRID_POINTS - 1) - 1);
                    points[n++] = axis == 0 ? fixed : along;
                    points[n++] = axis == 0 ? along : fixed;
                }
            }
        }
        glBindVertexArray(gridVao);
        glBindBuffer(GL_ARRAY_BUFFER, glGenBuffers());
        glBufferData(GL_ARRAY_BUFFER, points, GL_STATIC_DRAW);
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0);
        glEnableVertexAttribArray(0);
    }

    /** Sends out a wave, replacing the oldest if all are in flight. */
    void wave() {
        int slot = 0;
        for (int i = 0; i < WAVES; i++) {
            if (waveAge[i] < 0) { slot = i; break; }
            if (waveAge[i] > waveAge[slot]) slot = i;
        }
        waveAge[slot] = 0;
        sinceWave = 0;
    }

    /** @param mouseX,mouseY pointer position in -1..1, which leans the camera slightly */
    void update(float dt, SessionView session, float mouseX, float mouseY) {
        // Log scale: 100 KB/s already glows, 100 MB/s is blazing.
        float target = (float) Math.clamp(Math.log10(Math.max(session.liveRate(), 1) / 50_000) / 3.3, 0, 1);
        feed += (target - feed) * Math.min(dt * 0.8f, 1);
        time += dt;
        spin += dt * (0.55f + 2.2f * feed);
        yaw += dt * 0.016f;
        lookX += (mouseX - lookX) * Math.min(dt * 2, 1);
        lookY += (mouseY - lookY) * Math.min(dt * 2, 1);
        sinceWave += dt;
        for (int i = 0; i < WAVES; i++) {
            if (waveAge[i] >= 0) waveAge[i] = waveAge[i] > 6 ? -1 : waveAge[i] + dt;
        }
        if (lastPieces >= 0 && session.piecesPassed() > lastPieces && sinceWave > 2.4f) wave();
        lastPieces = session.piecesPassed();
    }

    void draw(int width, int height, float centreX, float centreY, float listTop, SessionView session) {
        measure();
        float aspect = (float) width / height;
        float zoom = 0.040f * Math.min(1, aspect / 1.35f);
        float[] camera = camera(yaw + lookX * 0.10f, 0.150f + lookY * 0.05f, -0.10f);

        scene.resize(Math.round(width * scale), Math.round(height * scale));
        scene.bind();
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_CULL_FACE);
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_SCISSOR_TEST);
        glColorMask(true, true, true, true);
        glActiveTexture(GL_TEXTURE0);

        hole.use().set("resolution", scene.width, scene.height).set("centre", centreX, centreY)
                .set("zoom", zoom).matrix("camera", camera).set("distance0", DISTANCE).set("time", time)
                .set("spin", spin).set("feed", feed).set("waveAge", waveAge).set("steps", 170);
        fullScreen();

        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE);
        grid.use().set("centre", centreX, centreY).set("zoom", zoom).matrix("camera", camera)
                .set("distance0", DISTANCE).set("aspect", aspect).set("time", time).set("feed", feed).set("waveAge", waveAge);
        glBindVertexArray(gridVao);
        for (int line = 0; line < GRID_LINES * 2; line++) glDrawArrays(GL_LINE_STRIP, line * GRID_POINTS, GRID_POINTS);

        int points = fillPeers(session);
        if (points > 0) {
            peers.use().set("centre", centreX, centreY).set("zoom", zoom).matrix("camera", camera)
                    .set("distance0", DISTANCE).set("aspect", aspect).set("pixel", scene.height / 430f);
            glBindVertexArray(peerVao);
            glBindBuffer(GL_ARRAY_BUFFER, peerBuffer);
            glBufferSubData(GL_ARRAY_BUFFER, 0, Arrays.copyOf(peerData, points * FLOATS));
            glDrawArrays(GL_POINTS, 0, points);
        }
        glDisable(GL_BLEND);

        blurInto(scene, nearA, nearB, width / 4, height / 4, 0.9f);
        blurInto(nearA, farA, farB, width / 14, height / 14, 0);

        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, width, height);
        bindTexture(0, scene);
        bindTexture(1, nearA);
        bindTexture(2, farA);
        glActiveTexture(GL_TEXTURE0);
        compose.use().set("scene", 0).set("glowNear", 1).set("glowFar", 2).set("glow", 0.8f + 0.25f * feed).set("listTop", listTop);
        fullScreen();
        glEndQuery(GL_TIME_ELAPSED);
        frame++;
    }

    /** Reads an earlier frame's GPU time and trades resolution for speed, so weak graphics stay smooth. */
    private void measure() {
        int slot = (int) (frame % timers.length);
        if (frame >= timers.length && glGetQueryObjecti(timers[slot], GL_QUERY_RESULT_AVAILABLE) != 0) {
            gpuMs += (glGetQueryObjecti64(timers[slot], GL_QUERY_RESULT) / 1e6 - gpuMs) * 0.1;
            if (frame % 30 == 0) {
                if (gpuMs > GPU_BUDGET_MS * 1.25) scale = Math.max(0.3f, scale * 0.88f);
                else if (gpuMs < GPU_BUDGET_MS * 0.6) scale = Math.min(1f, scale * 1.08f);
            }
        }
        glBeginQuery(GL_TIME_ELAPSED, timers[slot]);
    }

    void fixScale(float value) {
        scale = value;
        gpuMs = GPU_BUDGET_MS;
        frame = 0;
    }

    private int fillPeers(SessionView session) {
        int count = 0, n = 0;
        for (TorrentView torrent : session.torrents()) {
            for (PeerView peer : torrent.peers()) {
                if (count >= MAX_PEERS) return count * PER_PEER;
                count++;
                int seed = peer.address().hashCode() * 0x9E3779B9;
                float pace = (float) Math.clamp(Math.log10(Math.max(peer.down(), 1000) / 1000) / 4, 0, 1);
                for (int k = 0; k < PER_PEER; k++) {
                    int bits = Integer.rotateLeft(seed, 7 * k) * 0x85EBCA6B;
                    float a = (bits & 0xFFFF) / 65535f, b = (bits >>> 16) / 65535f;
                    float period = 13 - 8 * pace;
                    peerData[n++] = a * 6.2832f;
                    peerData[n++] = 10 + 9 * b;
                    peerData[n++] = (time / period + b + k / (float) PER_PEER) % 1;
                    peerData[n++] = (a - 0.5f) * 1.6f;
                    peerData[n++] = pace;
                    peerData[n++] = peer.down() > 0 ? 0.5f + 1.1f * pace : 0.16f;
                }
            }
        }
        return count * PER_PEER;
    }

    private void blurInto(Target source, Target a, Target b, int width, int height, float threshold) {
        a.resize(width, height);
        b.resize(width, height);
        blur.use().set("source", 0);
        for (int pass = 0; pass < 3; pass++) {
            b.bind();
            bindTexture(0, pass == 0 ? source : a);
            blur.set("direction", (1f + pass) / b.width, 0).set("threshold", pass == 0 ? threshold : 0);
            fullScreen();
            a.bind();
            bindTexture(0, b);
            blur.set("direction", 0, (1f + pass) / a.height).set("threshold", 0f);
            fullScreen();
        }
    }

    private static void bindTexture(int unit, Target target) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(GL_TEXTURE_2D, target.texture);
    }

    private void fullScreen() {
        glBindVertexArray(emptyVao);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    /** Column-major camera-to-world rotation. */
    private static float[] camera(float yaw, float pitch, float roll) {
        float cy = (float) Math.cos(yaw), sy = (float) Math.sin(yaw);
        float cp = (float) Math.cos(pitch), sp = (float) Math.sin(pitch);
        float cr = (float) Math.cos(roll), sr = (float) Math.sin(roll);
        float[] right = {cy, 0, -sy}, up = {-sp * sy, cp, -sp * cy}, back = {cp * sy, sp, cp * cy};
        float[] m = new float[9];
        for (int i = 0; i < 3; i++) {
            m[i] = right[i] * cr + up[i] * sr;
            m[3 + i] = up[i] * cr - right[i] * sr;
            m[6 + i] = back[i];
        }
        return m;
    }
}
