package app.bytehole.net;

import java.util.Map;

/** The network connection that carries this PC's internet traffic. Zero or empty means unknown. {@code gateway} is the router. */
public record Link(Kind kind, String adapter, long mbps, int signalPercent, String radio, String band,
                   boolean vpn, boolean hasEthernetPort, String gateway) {
    public enum Kind { ETHERNET, WIFI, MOBILE, UNKNOWN }

    public static final Link UNKNOWN = new Link(Kind.UNKNOWN, "", 0, 0, "", "", false, false, "");

    /** Reads the name=value lines that netinfo.ps1 prints. */
    public static Link parse(Map<String, String> v) {
        String media = v.getOrDefault("media", ""), type = v.getOrDefault("type", "");
        String description = v.getOrDefault("description", "");
        Kind kind = media.contains("802.11") || type.equals("71") ? Kind.WIFI
                : media.contains("WAN") || type.equals("243") || type.equals("244") ? Kind.MOBILE
                : media.equals("802.3") || type.equals("6") ? Kind.ETHERNET
                : Kind.UNKNOWN;
        boolean tunnelled = type.equals("131") || type.equals("53") || type.equals("23")
                || description.matches("(?i).*(WireGuard|Wintun|TAP-|OpenVPN|NordLynx|VPN|Tunnel).*");
        return new Link(kind, description, number(v.get("speed")) / 1_000_000, (int) number(v.get("signal")),
                v.getOrDefault("radio", ""), v.getOrDefault("band", "").replace(',', '.'),
                tunnelled || Boolean.parseBoolean(v.get("tunnel")), Boolean.parseBoolean(v.get("port")), v.getOrDefault("gateway", "").replace("0.0.0.0", ""));
    }

    private static long number(String text) {
        try {
            return text == null || text.isBlank() ? 0 : Long.parseLong(text.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
