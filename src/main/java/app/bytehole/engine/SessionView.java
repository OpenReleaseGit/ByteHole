package app.bytehole.engine;

import java.util.List;

/** Immutable picture of the whole session. {@code history} holds one live-rate sample per second, oldest first. */
public record SessionView(
        List<TorrentView> torrents,
        double liveRate, double trueRate, double uploadRate,
        int connected, long dhtNodes, boolean reachable, boolean portMapped, int port,
        int uploadCap, long piecesPassed, double linePeak, float[] history) {

    public static final SessionView EMPTY =
            new SessionView(List.of(), 0, -1, 0, 0, 0, false, false, 0, 0, 0, 0, new float[0]);

    public boolean isDownloading() {
        return torrents.stream().anyMatch(TorrentView::isActiveDownload);
    }
}
