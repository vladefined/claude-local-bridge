package dev.vladefined.taskbridge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Stand-in for the notes run: writes what it got on stdin to BRIDGE.md in the current folder,
 * then stays alive {@code args[0]} ms. Claude flags after it are ignored.
 */
public final class FakeNotes {

    public static void main(String[] args) throws Exception {
        byte[] prompt = System.in.readAllBytes();
        Files.write(Path.of("BRIDGE.md"), prompt);
        Thread.sleep(Long.parseLong(args[0]));
    }

    static List<String> command(long lingerMillis) {
        String java = ProcessHandle.current().info().command().orElse("java");
        return List.of(java, "-cp", System.getProperty("java.class.path"), FakeNotes.class.getName(),
                String.valueOf(lingerMillis));
    }
}
