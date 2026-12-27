package app.bytehole.net;

import app.bytehole.net.PostDetails.Details;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PostDetailsTest {

    @Test
    void parsesRuTrackerTopicWithFieldsDescriptionAndSpoilers() {
        String html = """
                <html><body>
                <table><tr><td class="nav w100"><a href="/">Список форумов</a> &raquo; <a href="/f1">Виртуальные инструменты</a> &raquo; <a href="/f2">VSTi</a></td></tr></table>
                <table><tbody>
                  <tr>
                    <td><p class="nick"><a href="/u1">AudioMaster</a></p></td>
                    <td>
                      <a class="p-link small" href="#p1">18-Ноя-24 14:22</a>
                      <div class="post_body">
                        <span class="post-b">Год выпуска</span>: 2024<br>
                        <span class="post-b">Версия</span>: 5.1.2<br>
                        <span class="post-b">Разработчик</span>: reFX<br>
                        <span class="post-b">Формат</span>: STANDALONE, VSTi, VST3, AAX<br>
                        <span class="post-b">Описание</span>: Флагманский ROMpler синтезатор для электронной музыки.<br>
                        Включает обновлённую библиотеку пресетов.<br>
                        <div class="sp-wrap">
                          <div class="sp-head">Список расширений</div>
                          <div class="sp-body"><ul><li>Future Bass Vol. 2</li><li>EDM Classics</li></ul></div>
                        </div>
                        <script>alert('xss')</script>
                      </div>
                    </td>
                  </tr>
                </tbody></table>
                </body></html>
                """;

        Details d = PostDetails.parseHtml(html, "https://rutracker.org/forum/viewtopic.php?t=12345");
        assertEquals("AudioMaster", d.author());
        assertEquals("18-Ноя-24 14:22", d.posted());
        assertTrue(d.categoryPath().contains("Виртуальные инструменты"));
        assertEquals(4, d.fields().size());
        assertEquals("Версия", d.fields().get(1)[0]);
        assertEquals("5.1.2", d.fields().get(1)[1]);
        assertTrue(d.summary().contains("Флагманский ROMpler синтезатор"));
        assertFalse(d.summary().contains("alert('xss')"));
        assertEquals(1, d.spoilers().size());
        assertEquals("Список расширений", d.spoilers().getFirst().title());
        assertTrue(d.spoilers().getFirst().body().contains("• Future Bass Vol. 2"));
    }

    @Test
    void parsesInternetArchiveMetadataWithFilesAndCleanDescription() {
        String json = """
                {
                  "metadata": {
                    "creator": "Yuval Test",
                    "date": "2024-09-10",
                    "mediatype": "texts",
                    "language": "eng",
                    "collection": ["opensource", "books"],
                    "description": "<p>A readable <b>archive</b> description.</p><script>evil()</script>"
                  },
                  "files": [
                    {"name": "nexus_meta.xml", "size": "512"},
                    {"name": "nexus.epub", "size": "18400000"},
                    {"name": "nexus.pdf", "size": "24100000"}
                  ]
                }
                """;

        Details d = PostDetails.parseArchiveMetadata(json, "https://archive.org/details/nexus");
        assertEquals("Yuval Test", d.author());
        assertEquals("2024-09-10", d.posted());
        assertTrue(d.summary().contains("A readable archive description."));
        assertFalse(d.summary().contains("evil()"));
        assertEquals(2, d.files().size());
        assertEquals("nexus.epub", d.files().getFirst().name());
        assertEquals(18400000L, d.files().getFirst().size());
    }

    @Test
    void fallsBackCleanlyToMetaDescriptionOnGenericPage() {
        String html = """
                <html><head><meta name="description" content="Complete open-source Linux studio live image with audio tools."></head>
                <body><nav>Menu</nav></body></html>
                """;
        Details d = PostDetails.parseHtml(html, "https://example.org/item/1");
        assertEquals("Complete open-source Linux studio live image with audio tools.", d.summary());
        assertTrue(d.toJson().contains("\"summary\":\"Complete open-source Linux studio live image"));
    }
}
