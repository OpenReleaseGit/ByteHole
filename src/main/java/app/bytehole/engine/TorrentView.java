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
        List<FileView> files, List<PeerView> peers, Extra extra) {

    /**
     * @param watch downloading in order, to be played early
     * @param ready how much of the playable file can be played from its start, or -1 when nothing in it plays
     * @param playable full path of that file, or null
     * @param warning why this torrent looks suspicious, or null
     * @param speeds the speed over its whole life, one point every {@code speedStep} seconds; only for the open torrent
     * @param uploaded bytes sent to others over its whole life
     * @param sharedSeconds time spent sharing since it finished
     * @param oldCopy the folder that still holds the files from before a move, once they are no longer needed, or null
     * @param outside saved outside the download folder, and can be moved into it now
     * @param merge the other torrents with the same files that are helping, and what they brought
     * @param finishedAt when it finished, in milliseconds since 1970, or 0
     */
    public record Extra(boolean watch, float ready, String playable, String warning, int speedStep, float[] speeds,
                        long uploaded, long sharedSeconds, long finishedAt, String oldCopy, boolean outside, Merge merge) {}

    /** Whether other torrents may help at all, how many are helping a download, how many are being checked, and the bytes they brought so far. */
    public record Merge(boolean able, int helping, int checking, long bytes) {}

    public enum Phase {
        CHECKING("Checking files"), REBUILDING("Rebuilding its file"), METADATA("Fetching file list"), DOWNLOADING("Downloading"),
        REVIEW("Choose files"), QUEUED("Waiting its turn"), SEEDING("Seeding"), DONE("Finished"), PAUSED("Paused"), FAILED("Stopped by an error");

        public final String label;

        Phase(String label) { this.label = label; }
    }

    public record FileView(int index, String name, long size, long done, boolean wanted, boolean suspect) {}

    public record PeerView(String address, String client, double down, double up, float progress, boolean offering) {}

    public boolean isActiveDownload() {
        return phase == Phase.DOWNLOADING || phase == Phase.METADATA;
    }
}
