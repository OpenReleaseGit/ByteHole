package app.bytehole.engine;

import java.util.List;

/**
 * Immutable picture of the whole session. {@code history} holds one live-rate sample per second, oldest first.
 * {@code freeBytes} is the room left where downloads go, {@code gentle} whether the scheduled limits apply now, and
 * {@code guarded} whether everything is stopped because the VPN is off.
 */
public record SessionView(
        List<TorrentView> torrents,
        double liveRate, double trueRate, double uploadRate,
        int connected, long dhtNodes, boolean reachable, boolean portMapped, int port,
        int uploadCap, long piecesPassed, double linePeak, float[] history,
        long freeBytes, boolean gentle, boolean guarded) {

    public static final SessionView EMPTY =
            new SessionView(List.of(), 0, -1, 0, 0, 0, false, false, 0, 0, 0, 0, new float[0], -1, false, false);

    public boolean isDownloading() {
        return torrents.stream().anyMatch(TorrentView::isActiveDownload);
    }
}
