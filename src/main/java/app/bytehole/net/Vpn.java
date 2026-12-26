package app.bytehole.net;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Finds the VPN's network adapter, and this PC's own address on the home network. */
public final class Vpn {
    private static final Pattern TUNNEL = Pattern.compile(
            "wireguard|wintun|tap-|tap0|tun\\d|wg\\d|openvpn|nordlynx|proton|mullvad|expressvpn|surfshark|\\bvpn|vpn\\b|\\btunnel\\b");
    /** Tunnels that do not carry internet traffic, or do not hide it. */
    private static final Pattern NOT_A_VPN = Pattern.compile("teredo|6to4|isatap|tailscale|zerotier|hamachi|wfp|packet|filter|miniport");
    private static final Pattern VIRTUAL = Pattern.compile("virtual|vmware|hyper-v|vethernet|wsl|docker|bluetooth|veth|br-");

    private Vpn() {}

    /** The addresses of the VPN adapter that is up now, or none. {@code name} picks one adapter by part of its name; blank finds it. */
    public static List<InetAddress> addresses(String name) {
        String wanted = name.strip().toLowerCase(Locale.ROOT);
        try {
            for (NetworkInterface card : (Iterable<NetworkInterface>) NetworkInterface.networkInterfaces()::iterator) {
                String label = label(card);
                if (!(wanted.isEmpty() ? isVpn(label) : label.contains(wanted)) || !card.isUp() || card.isLoopback()) continue;
                List<InetAddress> found = card.inetAddresses().filter(a -> !a.isLinkLocalAddress()).toList();
                if (!found.isEmpty()) return found;
            }
        } catch (SocketException e) {
            // Treated as no VPN, which is the safe answer.
        }
        return List.of();
    }

    static boolean isVpn(String label) { return TUNNEL.matcher(label).find() && !NOT_A_VPN.matcher(label).find(); }

    /** An address and port the way libtorrent's interface lists want them. */
    public static String endpoint(InetAddress address, int port) {
        String text = address.getHostAddress().replaceFirst("%.*", "");
        return (address instanceof Inet6Address ? "[" + text + "]" : text) + ":" + port;
    }

    /** This PC's address on the home network, for a phone on the same network, or null. */
    public static String homeAddress(String preferredAdapter) {
        List<String> others = new ArrayList<>();
        try {
            for (NetworkInterface card : (Iterable<NetworkInterface>) NetworkInterface.networkInterfaces()::iterator) {
                String label = label(card);
                if (!card.isUp() || card.isLoopback() || isVpn(label)) continue;
                for (InetAddress a : (Iterable<InetAddress>) card.inetAddresses()::iterator) {
                    if (a instanceof Inet6Address || !a.isSiteLocalAddress()) continue;
                    if (!preferredAdapter.isEmpty() && preferredAdapter.equals(card.getDisplayName())) return a.getHostAddress();
                    if (VIRTUAL.matcher(label).find()) others.addLast(a.getHostAddress());
                    else others.addFirst(a.getHostAddress());
                }
            }
        } catch (SocketException e) {
            return null;
        }
        return others.isEmpty() ? null : others.getFirst();
    }

    private static String label(NetworkInterface card) {
        return (card.getName() + " " + card.getDisplayName()).toLowerCase(Locale.ROOT);
    }
}
