package app.bytehole.web;

import app.bytehole.core.Config;
import app.bytehole.core.Log;
import app.bytehole.net.Tunnel;
import app.bytehole.net.Vpn;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.concurrent.Executors;

/**
 * The second way in, for a phone. It is closed unless the user opens it, has its own key, and offers only a small page.
 * A Cloudflare Tunnel leads to it from anywhere; without one, it can be reached on the home network. Making a new key locks out every phone paired before.
 */
final class PhoneDoor {
    private static final int DEFAULT_PORT = 41088;

    private final Config config;
    private final HttpHandler handler;
    private final Tunnel tunnel;
    private HttpServer http;

    PhoneDoor(Config config, Tunnel tunnel, HttpHandler handler) {
        this.config = config;
        this.tunnel = tunnel;
        this.handler = handler;
    }

    /** Opens or closes the door. Returns what went wrong, or null. */
    synchronized String open(boolean on) {
        if (on == (http != null)) return null;
        if (!on) {
            tunnel.stop();
            http.stop(0);
            http = null;
            return null;
        }
        try {
            http = listen(config.number("phonePort", DEFAULT_PORT));
        } catch (IOException e) {
            try {
                http = listen(0);           // that port is taken, any other will do
            } catch (IOException again) {
                Log.error("Phone remote could not start", again);
                return "The phone remote could not start: " + again.getMessage();
            }
        }
        config.set("phonePort", Integer.toString(http.getAddress().getPort()));
        tunnel.start(http.getAddress().getPort());
        return null;
    }

    private HttpServer listen(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 16);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", handler);
        server.start();
        return server;
    }

    synchronized boolean isOpen() { return http != null; }

    synchronized String key() {
        String saved = config.text("phoneKey", "");
        return saved.isEmpty() ? newKey() : saved;
    }

    synchronized String newKey() {
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        String key = HexFormat.of().formatHex(random);
        config.set("phoneKey", key);
        return key;
    }

    /** Which way {@link #address} leads: "opening" means the tunnel is on its way, so there is no address yet. */
    String way() { return tunnel.address() != null ? "tunnel" : tunnel.isFailing() ? "home" : "opening"; }

    /** What the phone opens, or null while the door is closed, the tunnel is opening or this PC is on no network. */
    synchronized String address(String adapter) {
        String open = tunnel.address();
        if (http != null && open != null) return open + "/?k=" + key();
        if (!tunnel.isFailing()) return null;
        String host = http == null ? null : Vpn.homeAddress(adapter);
        return host == null ? null : "http://" + host + ":" + http.getAddress().getPort() + "/?k=" + key();
    }
}
