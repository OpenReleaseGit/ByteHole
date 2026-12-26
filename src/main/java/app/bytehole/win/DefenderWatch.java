package app.bytehole.win;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/** Reads what Microsoft Defender found from the Windows event log. */
public final class DefenderWatch {
    /** @param files the files it concerns, without what it found inside archives */
    public record Finding(Instant at, String threat, List<Path> files) {}

    private static final String LOG = "Microsoft-Windows-Windows Defender/Operational";

    private DefenderWatch() {}

    /** Everything Defender detected or acted on after a moment, oldest first. */
    public static List<Finding> since(Instant after) throws IOException, InterruptedException {
        if (!Windows.PRESENT) return List.of();
        // 1116: found something. 1117: acted on it. 1118 and 1119: tried to and could not.
        String query = "*[System[(EventID>=1116 and EventID<=1119) and TimeCreated[@SystemTime>'" + after + "']]]";
        Process process = new ProcessBuilder("wevtutil.exe", "qe", LOG, "/q:" + query, "/f:xml", "/uni:true", "/c:200")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        process.getOutputStream().close();
        byte[] output = process.getInputStream().readAllBytes();
        if (!process.waitFor(30, TimeUnit.SECONDS)) process.destroy();
        else if (process.exitValue() != 0) throw new IOException("the Defender log cannot be read, code " + process.exitValue());
        return parse(new String(output, StandardCharsets.UTF_16LE));
    }

    /** Reads the events, which come one after another without anything around them. */
    static List<Finding> parse(String events) throws IOException {
        int start = events.indexOf("<Event");
        if (start < 0) return List.of();
        List<Finding> findings = new ArrayList<>();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            NodeList list = factory.newDocumentBuilder().parse(new InputSource(new StringReader("<all>" + events.substring(start).replace("\0", "") + "</all>")))
                    .getElementsByTagName("Event");
            for (int i = 0; i < list.getLength(); i++) {
                Element event = (Element) list.item(i);
                String at = ((Element) event.getElementsByTagName("TimeCreated").item(0)).getAttribute("SystemTime");
                List<Path> files = files(data(event, "Path"));
                if (!files.isEmpty()) findings.add(new Finding(Instant.parse(at), data(event, "Threat Name"), files));
            }
        } catch (javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException | DateTimeParseException | NullPointerException e) {
            throw new IOException("the Defender log is not what was expected", e);
        }
        return findings;
    }

    private static String data(Element event, String name) {
        NodeList all = event.getElementsByTagName("Data");
        for (int i = 0; i < all.getLength(); i++) if (((Element) all.item(i)).getAttribute("Name").equals(name)) return all.item(i).getTextContent().strip();
        return "";
    }

    /** Takes the files out of text such as {@code containerfile:_D:\a.zip; file:_D:\a.zip->setup.exe}. */
    private static List<Path> files(String text) {
        List<Path> files = new ArrayList<>();
        for (String part : text.split(";\\s*(?=[a-zA-Z]+:_)")) {
            int mark = part.indexOf(":_");
            if (mark < 0 || !part.substring(0, mark).toLowerCase(java.util.Locale.ROOT).endsWith("file")) continue;
            String name = part.substring(mark + 2);
            if (name.contains("->")) name = name.substring(0, name.indexOf("->"));
            try {
                Path file = Path.of(name.strip());
                if (!files.contains(file)) files.add(file);
            } catch (InvalidPathException e) {
                // Not a file on a drive.
            }
        }
        return files;
    }
}
