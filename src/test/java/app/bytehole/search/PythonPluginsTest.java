package app.bytehole.search;

import app.bytehole.core.Config;
import app.bytehole.net.Search;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PythonPluginsTest {

    @Test
    void installsSearchesDownloadsTogglesAndRemovesQbtPlugin(@TempDir Path dir) throws Exception {
        HttpServer site = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            String baseUrl = "http://127.0.0.1:" + site.getAddress().getPort();
            site.createContext("/search", ex -> {
                String q = ex.getRequestURI().getRawQuery();
                String body = "{\"items\":[{\"name\":\"Ubuntu 26.10 (" + q + ")\",\"size\":\"2.5 GB\",\"seeds\":128,\"leech\":42,\"link\":\"" + baseUrl + "/item/1\"}]}";
                byte[] out = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            site.createContext("/item/1", ex -> {
                byte[] out = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Ubuntu".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            site.start();

            String pluginSource = """
                    import json
                    from novaprinter import prettyPrinter
                    from helpers import retrieve_url

                    class demo_qbt(object):
                        url = '%s'
                        name = 'Demo QBT Tracker'
                        supported_categories = {'all': '0', 'movies': '200', 'software': '300'}

                        def search(self, what, cat='all'):
                            raw = retrieve_url(f"{self.url}/search?q={what}&c={self.supported_categories.get(cat, '0')}")
                            data = json.loads(raw)
                            for item in data['items']:
                                prettyPrinter({
                                    'link': item['link'],
                                    'name': item['name'],
                                    'size': item['size'],
                                    'seeds': item['seeds'],
                                    'leech': item['leech'],
                                    'engine_url': self.url,
                                    'desc_link': item['link'],
                                })

                        def download_torrent(self, info):
                            magnet = retrieve_url(info).strip()
                            print(magnet + ' ' + info)
                    """.formatted(baseUrl);

            Config config = new Config(dir.resolve("settings.properties"));
            PythonPlugins plugins = new PythonPlugins(config);
            assertTrue(plugins.runtime().available(), "python3 should be available in test environment");

            PythonPlugins.Outcome installed = plugins.installFromSource("demo_qbt.py", pluginSource.getBytes(StandardCharsets.UTF_8), "");
            assertTrue(installed.ok(), installed.message());
            assertEquals("demo_qbt", installed.plugin().id());
            assertEquals("Demo QBT Tracker", installed.plugin().name());
            assertTrue(installed.plugin().hasDownload());
            assertTrue(installed.plugin().categories().contains("movies"));

            Provider provider = plugins.provider("demo_qbt");
            assertNotNull(provider);
            List<Search.Result> results = provider.search("ubuntu", "movies");
            assertEquals(1, results.size());
            Search.Result r = results.get(0);
            assertTrue(r.title().contains("Ubuntu 26.10") && r.title().contains("c=200"), r.title());
            assertEquals(128, r.seeds());
            assertEquals(42, r.peers());
            assertTrue(r.size() > 2_000_000_000L, "Expected ~2.5 GB in bytes, got " + r.size());
            assertEquals("Demo QBT Tracker", r.source());

            app.bytehole.net.Web.Reply fetched = provider.fetch(r);
            assertNotNull(fetched);
            assertNotNull(fetched.magnet());
            assertTrue(fetched.magnet().startsWith("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"), fetched.magnet());

            plugins.toggle("demo_qbt", false);
            assertTrue(plugins.activeProviders().isEmpty());
            plugins.toggle("demo_qbt", true);
            assertEquals(1, plugins.activeProviders().size());

            plugins.remove("demo_qbt");
            assertTrue(plugins.list().isEmpty());
        } finally {
            site.stop(0);
        }
    }

    @Test
    void installsAndUpdatesPluginFromHttpUrlAndRejectsInvalidPlugin(@TempDir Path dir) throws Exception {
        HttpServer host = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        try {
            String[] version = {"v1"};
            host.createContext("/plug.py", ex -> {
                String src = """
                        from novaprinter import prettyPrinter
                        class url_plug(object):
                            url = 'https://example.org'
                            name = 'URL Plugin %s'
                            supported_categories = {'all': '0'}
                            def search(self, what, cat='all'):
                                prettyPrinter({'link': 'magnet:?xt=urn:btih:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'name': what, 'size': '100 MB', 'seeds': 5, 'leech': 1, 'engine_url': self.url})
                        """.formatted(version[0]);
                byte[] out = src.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            host.start();

            Config config = new Config(dir.resolve("settings.properties"));
            PythonPlugins plugins = new PythonPlugins(config);
            String url = "http://127.0.0.1:" + host.getAddress().getPort() + "/plug.py";

            PythonPlugins.Outcome out = plugins.installFromUrl(url);
            assertTrue(out.ok(), out.message());
            assertEquals("URL Plugin v1", out.plugin().name());

            version[0] = "v2";
            String summary = plugins.updateAll();
            assertTrue(summary.contains("1"), summary);
            assertEquals("URL Plugin v2", plugins.list().get(0).name());

            PythonPlugins.Outcome bad = plugins.installFromSource("broken.py", "def not_a_plugin(): pass".getBytes(StandardCharsets.UTF_8), "");
            assertFalse(bad.ok());
        } finally {
            host.stop(0);
        }
    }

    @Test
    void parsesNovaLinesAndSizes() {
        List<Search.Result> out = PythonPlugins.parseLines(
                "magnet:?xt=urn:btih:123|Big Buck Bunny|1.5 GiB|40|12|https://ex.org|https://ex.org/1\n" +
                "https://ex.org/t.torrent|Debian ISO|700 MB|10|2|https://ex.org\n",
                "TestEngine",
                "movies");
        assertEquals(2, out.size());
        assertEquals("Big Buck Bunny", out.get(0).title());
        assertEquals(40, out.get(0).seeds());
        assertEquals(12, out.get(0).peers());
        assertEquals(Search.Type.VIDEO, out.get(0).type());
        assertEquals("Movie", out.get(0).label());
        assertEquals("Movie", out.get(0).sub());
        assertTrue(app.bytehole.net.Thumbs.eligible(out.get(0)));
        assertTrue(out.get(0).size() > 1_500_000_000L);
        assertEquals("TestEngine", out.get(0).source());

        List<Search.Result> games = PythonPlugins.parseLines(
                "magnet:?xt=urn:btih:456|Hades II [FitGirl Repack]|4.2 GB|95|11|https://ex.org\n",
                "GameEngine",
                "games");
        assertEquals(1, games.size());
        assertEquals(Search.Type.GAME, games.get(0).type());
        assertFalse(games.get(0).label().isBlank());
        assertTrue(app.bytehole.net.Thumbs.eligible(games.get(0)));

        List<Search.Result> osIso = PythonPlugins.parseLines(
                "magnet:?xt=urn:btih:789|Ubuntu 26.04 Desktop amd64.iso|5.1 GB|300|20|https://ex.org\n",
                "DistroEngine",
                "all");
        assertEquals(1, osIso.size());
        assertEquals(Search.Type.SYSTEM, osIso.get(0).type());
        assertEquals("Linux OS", osIso.get(0).label());
        assertEquals("Linux", osIso.get(0).sub());
        assertFalse(app.bytehole.net.Thumbs.eligible(osIso.get(0)));
    }
}
