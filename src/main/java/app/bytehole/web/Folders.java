package app.bytehole.web;

import app.bytehole.core.Json;
import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** What the folder picker shows: the drives, the usual places, and the folders inside one folder. */
final class Folders {
    private static final int MOST = 2000;
    private static final List<String> PLACES = List.of("Downloads", "Desktop", "Documents", "Videos");

    private Folders() {}

    static String list(String wanted) {
        Path here = nearest(wanted);
        Json j = new Json().object().put("path", here.toString()).put("parent", here.getParent() == null ? null : here.getParent().toString());
        List<Path> inside = new ArrayList<>();
        String problem = null;
        try (DirectoryStream<Path> found = Files.newDirectoryStream(here, Folders::isShown)) {
            for (Path folder : found) if (inside.size() < MOST) inside.add(folder);
        } catch (IOException | RuntimeException e) {
            problem = "Windows does not let ByteHole look inside this folder.";
        }
        inside.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
        j.put("problem", problem).key("folders").array();
        inside.forEach(folder -> entry(j, folder.getFileName().toString(), folder).endObject());
        j.endArray().key("places").array();
        Path home = Path.of(System.getProperty("user.home"));
        for (String place : PLACES) if (Files.isDirectory(home.resolve(place))) entry(j, place, home.resolve(place)).endObject();
        j.endArray().key("drives").array();
        for (File root : File.listRoots()) {
            if (root.getTotalSpace() <= 0) continue;       // an empty card reader or a disconnected network drive
            entry(j, label(root.toPath()), root.toPath()).put("free", root.getUsableSpace()).put("total", root.getTotalSpace()).endObject();
        }
        return j.endArray().endObject().toString();
    }

    /** Makes a folder and returns what went wrong, or null. */
    static String create(String parent, String name) {
        if (name.isBlank() || name.matches(".*[\\\\/:*?\"<>|].*") || name.strip().matches("\\.+")) return "A folder name cannot be empty or contain \\ / : * ? \" < > |";
        try {
            Files.createDirectory(Path.of(parent).resolve(name.strip()));
            return null;
        } catch (java.nio.file.FileAlreadyExistsException e) {
            return "There is already something with that name here.";
        } catch (IOException | InvalidPathException e) {
            return "That folder could not be made here.";
        }
    }

    /** The wanted folder, or the closest one above it that exists. */
    private static Path nearest(String wanted) {
        try {
            for (Path path = Path.of(wanted).toAbsolutePath().normalize(); path != null; path = path.getParent()) if (Files.isDirectory(path)) return path;
        } catch (InvalidPathException e) {
            // Typed by hand and not a path at all.
        }
        return Path.of(System.getProperty("user.home"));
    }

    private static boolean isShown(Path path) {
        try {
            return Files.isDirectory(path) && !Files.isHidden(path) && !path.getFileName().toString().startsWith("$");
        } catch (IOException e) {
            return false;
        }
    }

    private static String label(Path root) {
        String letter = root.toString().replace("\\", "");
        try {
            FileStore store = Files.getFileStore(root);
            return store.name().isBlank() || letter.equals("/") ? letter : store.name() + " (" + letter + ")";
        } catch (IOException e) {
            return letter;
        }
    }

    private static Json entry(Json j, String name, Path path) {
        return j.object().put("name", name).put("path", path.toString());
    }
}
