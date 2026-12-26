package app.greedy.ui;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL33C.*;

import app.greedy.core.Config;
import app.greedy.core.Home;
import app.greedy.engine.Downloads;
import app.greedy.engine.SessionView;
import app.greedy.engine.TorrentView;
import app.greedy.engine.TorrentView.FileView;
import app.greedy.engine.TorrentView.PeerView;
import app.greedy.engine.TorrentView.Phase;
import app.greedy.engine.Verdict;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import org.lwjgl.BufferUtils;

/** Renders the interface with made-up downloads to a PNG: Preview scene out.png [width height]. */
final class Preview {
    public static void main(String[] args) throws Exception {
        String scene = args[0];
        Path dir = Files.createTempDirectory("preview");
        Config config = new Config(Home.at(dir).config());
        config.downloadDir(Path.of("D:\\Downloads\\Greedy Torrent"));
        Fake fake = new Fake(scene.equals("empty"));
        try (App app = new App(fake, config, Home.at(dir), false)) {
            if (args.length > 3) glfwSetWindowSize(app.window(), Integer.parseInt(args[2]), Integer.parseInt(args[3]));
            for (int i = 0; i < 5; i++) { glfwPollEvents(); glfwSwapBuffers(app.window()); Thread.sleep(40); }
            BlackHole hole = app.hole();
            hole.fixScale(1);
            for (int i = 0; i < 100; i++) hole.update(0.1f, fake.view(), 0, 0);
            if (scene.equals("wave")) {
                hole.wave();
                for (int i = 0; i < 9; i++) hole.update(0.1f, fake.view(), 0, 0);
            }
            if (scene.equals("open") || scene.equals("peers")) app.hud().select("a");
            if (scene.equals("settings")) app.hud().openSettings(true);
            if (scene.equals("remove")) { app.hud().select("a"); app.hud().askRemove(); }
            if (scene.equals("open")) app.hud().say("Overdrive is on. Windows is tuned for downloads.");
            app.frame(0.016f);
            if (!scene.equals("wave")) for (int i = 0; i < 2; i++) app.frame(1);
            save(new File(args[1]));
        }
    }

    private static void save(File out) throws Exception {
        int[] box = new int[4];
        glGetIntegerv(GL_VIEWPORT, box);
        ByteBuffer pixels = BufferUtils.createByteBuffer(box[2] * box[3] * 3);
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glReadPixels(0, 0, box[2], box[3], GL_RGB, GL_UNSIGNED_BYTE, pixels);
        BufferedImage image = new BufferedImage(box[2], box[3], BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < box[3]; y++) {
            for (int x = 0; x < box[2]; x++) {
                int i = ((box[3] - 1 - y) * box[2] + x) * 3;
                image.setRGB(x, y, (pixels.get(i) & 255) << 16 | (pixels.get(i + 1) & 255) << 8 | pixels.get(i + 2) & 255);
            }
        }
        ImageIO.write(image, "png", out);
    }

    private record Fake(boolean empty) implements Downloads {
        @Override
        public SessionView view() {
            if (empty) return new SessionView(List.of(), 0, -1, 0, 0, 341, false, true, 31337, 0, 0, new float[180]);
            float[] history = new float[180];
            for (int i = 0; i < history.length; i++) history[i] = (float) (2.2e7 + 9e6 * Math.sin(i * 0.13) + 5e6 * Math.sin(i * 0.71));
            List<PeerView> peers = new ArrayList<>();
            for (int i = 0; i < 90; i++) {
                peers.add(new PeerView("84.12." + i + "." + i * 7 % 255 + ":51413", i % 3 == 0 ? "qBittorrent 5.1.2" : "Transmission 4.0.6",
                        i < 40 ? 3e6 / (i + 1) : 0, 0, i % 4 == 0 ? 1 : i / 90f, i < 55));
            }
            List<FileView> files = List.of(new FileView(0, "ubuntu-26.04-desktop-amd64.iso", 6_200_000_000L, 2_700_000_000L, true),
                    new FileView(1, "SHA256SUMS", 612, 612, true), new FileView(2, "extras/release-notes-with-a-very-long-name-that-goes-on-and-on-until-it-cannot-fit.pdf", 5_400_000, 0, false));
            return new SessionView(List.of(
                    new TorrentView("a", "ubuntu-26.04-desktop-amd64.iso", Phase.DOWNLOADING, 0.42f, 2_700_000_000L, 6_200_000_000L,
                            2.61e7, 1.94e7, 1.71e7, 400_000, 180, 134, 158, 3_100_000, 147, 38, 55, 212,
                            new Verdict(Verdict.Level.LIMITED, "The swarm is the bottleneck", "55 of 147 peers will send to you, averaging 652 KB/s each. More seeds are the only thing that raises this."),
                            null, "D:\\Downloads", files, peers),
                    new TorrentView("b", "Blender Open Movies Collection 4K", Phase.PAUSED, 0.13f, 5_100_000_000L, 38_000_000_000L,
                            0, -1, 5e6, 0, -1, -1, 900, 0, 0, 0, 0, 12, null, null, "D:\\Downloads", List.of(), List.of()),
                    new TorrentView("c", "debian-13.2.0-amd64-DVD-1.iso", Phase.SEEDING, 1, 3_900_000_000L, 3_900_000_000L,
                            0, -1, 2e7, 1_200_000, 0, 0, 200, 0, 9, 0, 0, 80, null, null, "D:\\Downloads", List.of(), List.of())),
                    2.61e7, 1.94e7, 1.6e6, 156, 341, true, true, 31337, 2_000_000, 50, history);
        }
        @Override public String pollNotice() { return null; }
        @Override public void focus(String id) {}
        @Override public void addMagnet(String uri) {}
        @Override public void addFile(Path file) {}
        @Override public void pause(String id) {}
        @Override public void resume(String id) {}
        @Override public void recheck(String id) {}
        @Override public void setFileWanted(String id, int index, boolean wanted) {}
        @Override public void remove(String id, boolean deleteFiles) {}
    }
}
