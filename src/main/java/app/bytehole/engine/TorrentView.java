package app.bytehole.engine;

import java.util.List;

/** Immutable picture of one torrent, safe to read from the UI thread. */
public record TorrentView(
        String id, String name, Phase phase, float progress,
        long done, long wanted,
        double liveRate, double trueRate, double averageRate, double uploadRate,
        long secondsLeft, long liveSecondsLeft, long activeSeconds, long wasted,
        int connected, int seeds, int offering, int swarmSeeds,
        Verdict verdict, String error, String saveDir,
        List<FileView> files, List<PeerView> peers) {

    public enum Phase {
        CHECKING("Checking files"), METADATA("Fetching file list"), DOWNLOADING("Downloading"),
        SEEDING("Seeding"), DONE("Finished"), PAUSED("Paused"), FAILED("Stopped by an error");

        public final String label;

        Phase(String label) { this.label = label; }
    }

    public record FileView(int index, String name, long size, long done, boolean wanted) {}

    public record PeerView(String address, String client, double down, double up, float progress, boolean offering) {}

    public boolean isActiveDownload() {
        return phase == Phase.DOWNLOADING || phase == Phase.METADATA;
    }
}
