package app.bytehole.ai;

import java.util.Map;

/**
 * Something a rule in {@link FaultWatch} found wrong. {@code torrentId} is null when it concerns the whole connection.
 * {@code evidence} holds the numbers that tripped the rule, and {@code text} says it to the user in plain words.
 */
public record Fault(Kind kind, String torrentId, String text, Map<String, Object> evidence) {

    /** Every fault the app knows, with where the assistant should look first. */
    public enum Kind {
        SPEED_DROP("Compare the link, disk queue and sending peers with what they need to be. If other peers are available, ask for them; try tuning only if peers are plentiful."),
        STALLED("Look at seeds, offering peers and the verdict. Ask for more peers. If the swarm is dead, look for a healthier copy."),
        NO_PEERS("Check the VPN, the firewall and whether DHT is on and has nodes. Test the incoming port. Other torrents working means this one is dead."),
        NO_FULL_COPY("No seed is online and the peers lack parts. Tuning cannot help. Look for a healthier copy, and move others ahead of it."),
        METADATA_STUCK("The magnet link found nobody to give the file list. Ask for peers, then look for a copy with seeds."),
        NOBODY_SENDS("Peers are connected but none sends. Uploading earns slots, so check for a low upload limit. An open port helps."),
        PORT_CLOSED("Few peers and nobody can connect in. Test the port. Automatic port mapping or Overdrive's firewall rule may fix it."),
        WIFI_WEAK("The radio link is poor. Test the Wi-Fi. A cable, the 5 GHz band or a closer spot fixes it; torrent settings do not."),
        CABLE_LOST("The PC went from cable to Wi-Fi. Ask the user to check the plug."),
        BELOW_LINE("The line can carry far more than arrives. Work out whether seeds, Wi-Fi, limits or the VPN hold it back, then try tuning if many peers are connected."),
        UNSTEADY("Speed swings widely. Suspect Wi-Fi, a router overloaded by connections, or a disk that pauses. Fewer connections often helps a weak router."),
        DISK_SLOW("Data waits for the drive. Fewer downloads at once helps a hard disk. Check the drive type and free space."),
        DISK_LOW("There may not be room to finish. Say how much is missing. Never delete anything."),
        FAILED("The download stopped with an error. Explain it and what fixes it. Resuming is safe once the cause is gone."),
        BAD_DATA("Much of what arrived was thrown away. Bad peers or faulty memory or cabling cause this."),
        SUSPICIOUS("Judge the file list: does it match the name, size and format it claims? Say what looks wrong and which files to leave out."),
        THREAT("Defender reported a threat. Explain calmly what that means and to open Windows Security. Never call it a false alarm."),
        VPN_OFF("The VPN guard stopped everything because the VPN is off. That is by design. Ask the user to reconnect the VPN."),
        VPN_UNGUARDED("A VPN is on but the guard is not, so torrents would carry on outside it if it dropped. Suggest the guard."),
        NEW_RELEASE("A followed search found something new. Judge whether it is what the user follows, and suggest the best one.");

        public final String advice;

        Kind(String advice) { this.advice = advice; }

        public String code() { return name().toLowerCase(); }
    }
}
