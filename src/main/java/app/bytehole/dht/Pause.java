package app.bytehole.dht;

import app.bytehole.net.Vpn;
import java.net.InetAddress;
import java.util.List;

/** When the crawler has to hold still, and which network adapter it may use when it runs. */
final class Pause {
    /**
     * What is going on around the crawler. {@code gentle} is gentle mode slowing the app down, {@code vpnGuard} the
     * user's rule that torrents only go through the VPN, and {@code vpn} the addresses of the VPN adapter that is up now.
     */
    record Around(boolean gentle, boolean vpnGuard, List<InetAddress> vpn) {}

    /** The addresses a session listens on and sends from, the way libtorrent's settings want them. An empty {@code outgoing} leaves the choice to Windows. */
    record Bound(String listen, String outgoing) {}

    private Pause() {}

    /** Why the crawler may not run now, in words for the user, or empty. The VPN comes first: it is the one that must never be got wrong. */
    static String reason(Around now) {
        if (now.vpnGuard() && now.vpn().isEmpty()) return "Paused because your VPN is off. Nothing is sent until it is back.";
        if (now.gentle()) return "Paused while gentle mode keeps the PC usable.";
        return "";
    }

    /**
     * With the guard on, the crawler is tied to the VPN adapter's own address, exactly as the downloads are: if the VPN
     * drops, that address is gone and nothing can leave another way, even before the next look stops the session.
     */
    static Bound bound(Around now, int port) {
        if (!now.vpnGuard()) return new Bound("0.0.0.0:" + port + ",[::]:" + port, "");
        return new Bound(String.join(",", now.vpn().stream().map(a -> Vpn.endpoint(a, port)).toList()),
                String.join(",", now.vpn().stream().map(a -> a.getHostAddress().replaceFirst("%.*", "")).toList()));
    }
}
