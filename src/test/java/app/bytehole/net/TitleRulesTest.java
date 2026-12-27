package app.bytehole.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.bytehole.net.Classifier.Classification;
import app.bytehole.net.Classifier.Platform;
import app.bytehole.net.Classifier.Subtype;
import app.bytehole.net.Search.Result;
import app.bytehole.net.Search.Type;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TitleRulesTest {

    private static Result result(String title) {
        Classification c = Classifier.classify(title);
        return new Result(title, 0, 0, 0, "test", "magnet:?xt=urn:btih:0", c.type(), c.label(), c.sub(), c.year(), 0, "", "", "");
    }

    @Test
    void theLibraryIsLargeAndEveryLineReads() {
        assertTrue(TitleRules.size() >= 130, "rules: " + TitleRules.size());
    }

    @Test
    void aPluginForTwoSystemsIsListedUnderBoth() {
        Result r = result("Native Instruments Kontakt 7 v7.10.5 VST3 AAX x64 WIN/MAC");
        assertEquals(Type.SOFTWARE, r.type());
        assertEquals(List.of("Audio plugin", "Windows", "macOS"), TitleRules.subs(r));
        assertTrue(TitleRules.tags(r).containsAll(List.of("VST", "x64")), TitleRules.tags(r).toString());
    }

    @Test
    void theProcessorSaysWindowsOnlyWhenNothingElseIsNamed() {
        assertEquals(Set.of(Platform.WINDOWS), TitleRules.read("Some Tool 4.1 x64").platforms());
        assertEquals(Set.of(Platform.LINUX), TitleRules.read("Some Tool 4.1 x64 Linux").platforms());
        assertEquals(Set.of(Platform.WINDOWS, Platform.MACOS), TitleRules.read("Some Tool 4.1 x64 Win/Mac").platforms());
    }

    @Test
    void aSpaceInACueAlsoMatchesTheMarksBetweenWords() {
        assertEquals(Type.VIDEO, TitleRules.read("Some.Film.2020.WEB.DL.x264").type());
        assertEquals(Type.VIDEO, TitleRules.read("Some Film 2020 WEB-DL x264").type());
        assertEquals(null, TitleRules.read("Webdlx").type());
    }

    @Test
    void aProviderCategoryIsNotOverruledByATitle() {
        Classification c = Classifier.classify(new Classifier.Hints("FitGirl Repack explained", List.of(2040), List.of(), "", "prowlarr", 0));
        assertEquals(Type.VIDEO, c.type());
        assertEquals(Subtype.MOVIE, c.subtype());
    }

    @Test
    void sortsALargeCorpusOfRealTitles() throws Exception {
        List<String> wrong = new ArrayList<>();
        int read = 0;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                TitleRulesTest.class.getResourceAsStream("/classify/corpus.tsv"), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] part = line.split("\t", -1);
                read++;
                Result r = result(part[0]);
                List<String> subs = TitleRules.subs(r);
                List<String> tags = TitleRules.tags(r);
                StringBuilder fault = new StringBuilder();
                if (!r.type().name().equals(part[1])) fault.append(" type ").append(r.type()).append(" not ").append(part[1]);
                for (String sub : part[2].split(",")) if (!sub.isBlank() && !subs.contains(sub)) fault.append(" no sub ").append(sub).append(' ').append(subs);
                if (r.type() == Type.SOFTWARE || r.type() == Type.GAME || r.type() == Type.SYSTEM) {
                    List<String> wanted = List.of(part[2].split(","));
                    for (String sub : subs) if (!part[2].isBlank() && !wanted.contains(sub)) fault.append(" extra sub ").append(sub);
                }
                for (String tag : part[3].split(",")) if (!tag.isBlank() && !tags.contains(tag)) fault.append(" no tag ").append(tag).append(' ').append(tags);
                if (fault.length() > 0) wrong.add(part[0] + " ->" + fault);
            }
        }
        assertTrue(read >= 400, "titles: " + read);
        assertTrue(wrong.isEmpty(), wrong.size() + " of " + read + " wrong:\n" + String.join("\n", wrong));
    }
}
