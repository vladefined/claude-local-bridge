package dev.vladefined.taskbridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.vladefined.taskbridge.config.BridgeProperties;
import dev.vladefined.taskbridge.config.BridgeProperties.Folder;
import dev.vladefined.taskbridge.core.RunMode;
import dev.vladefined.taskbridge.runner.ClaudeRunner;
import dev.vladefined.taskbridge.runner.NotesRunner;

class NotesRunnerTest {

    static BridgeProperties props(List<String> command, Path out, String notesFile, Duration notesTimeout) {
        BridgeProperties p = ClaudeRunnerTest.PROPS;
        return new BridgeProperties(p.hmacSecret(), p.maxClockSkew(), p.approvalTtl(), 3000, 3500, null, null,
                new BridgeProperties.Runner(command, Duration.ofMinutes(20), out.toString(), Duration.ofDays(30),
                        "", Duration.ofMinutes(5), Duration.ofHours(2), Duration.ofSeconds(30), notesFile,
                        notesTimeout), p.folders());
    }

    static void waitFor(java.util.function.BooleanSupplier cond, Duration limit) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        while (!cond.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(50);
        }
    }

    @Test
    void notesRunResumesACopyAndMayEditOnlyTheNotesFile(@TempDir Path dir) {
        NotesRunner n = new NotesRunner(props(List.of("claude"), dir, "BRIDGE.md", Duration.ofMinutes(10)));
        assertThat(n.buildCommand("1b2c-3d")).containsExactly("claude", "-p", "--resume", "1b2c-3d",
                "--fork-session", "--allowedTools", "Read,Grep,Glob,Edit(./BRIDGE.md),Write(./BRIDGE.md)");
    }

    @Test
    void everyTaskIsToldToReadTheNotesOnlyWhenTheyAreOn(@TempDir Path dir) {
        var task = ClaudeRunnerTest.task(RunMode.NEW, null, "x");
        List<String> on = new ClaudeRunner(props(List.of("claude"), dir, "BRIDGE.md", Duration.ofMinutes(1)),
                new ObjectMapper()).buildCommand(task, ClaudeRunnerTest.FOLDER);
        assertThat(on).containsSequence("--append-system-prompt", NotesRunner.readNotesHint("BRIDGE.md"));
        List<String> off = new ClaudeRunner(props(List.of("claude"), dir, "", Duration.ofMinutes(1)),
                new ObjectMapper()).buildCommand(task, ClaudeRunnerTest.FOLDER);
        assertThat(off).doesNotContain("--append-system-prompt");
    }

    @Test
    void notesFileMustBeAPlainName(@TempDir Path dir) {
        assertThatThrownBy(() -> props(List.of("claude"), dir, "..\\x.md", Duration.ofMinutes(1)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> props(List.of("claude"), dir, "a b.md", Duration.ofMinutes(1)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void notesRunGetsThePromptOnStdinAndWritesInTheFolder(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        NotesRunner n = new NotesRunner(props(FakeNotes.command(0), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(1)));
        n.afterTask("t1", "x", new Folder(work.toString(), List.of(), null), "sess-1");
        Path notes = work.resolve("BRIDGE.md");
        waitFor(() -> Files.exists(notes), Duration.ofSeconds(20));
        waitFor(() -> Files.exists(dir.resolve("out/x/_notes/t1.txt")), Duration.ofSeconds(5));
        assertThat(Files.readString(notes)).contains("update BRIDGE.md", "do not commit");
    }

    @Test
    void offOrWithoutASessionNothingRuns(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        Folder f = new Folder(work.toString(), List.of(), null);
        new NotesRunner(props(FakeNotes.command(0), dir.resolve("out"), "", Duration.ofMinutes(1)))
                .afterTask("t1", "x", f, "sess-1");
        NotesRunner on = new NotesRunner(props(FakeNotes.command(0), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(1)));
        on.afterTask("t2", "x", f, null);
        on.afterTask("t3", "x", f, "bad id & del");
        Thread.sleep(1500);
        assertThat(work.resolve("BRIDGE.md")).doesNotExist();
    }

    @Test
    void aNewTaskStopsTheNotesRunInItsFolder(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        NotesRunner n = new NotesRunner(props(FakeNotes.command(60_000), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(5)));
        n.afterTask("t1", "x", new Folder(work.toString(), List.of(), null), "sess-1");
        waitFor(() -> Files.exists(work.resolve("BRIDGE.md")), Duration.ofSeconds(20));
        long before = ProcessHandle.current().children().count();
        long t0 = System.nanoTime();
        n.stopIn("x");
        waitFor(() -> ProcessHandle.current().children().count() < before, Duration.ofSeconds(10));
        assertThat(ProcessHandle.current().children().count()).isLessThan(before);
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void stoppedNotesHandTheirSessionToTheNextTask(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        Folder f = new Folder(work.toString(), List.of(), null);
        NotesRunner slow = new NotesRunner(props(FakeNotes.command(60_000), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(5)));
        slow.afterTask("t1", "x", f, "sess-1");
        waitFor(() -> Files.exists(work.resolve("BRIDGE.md")), Duration.ofSeconds(20));
        assertThat(slow.stopIn("x")).contains("sess-1");
        assertThat(slow.stopIn("x")).isEmpty();          // handed over once

        NotesRunner quick = new NotesRunner(props(FakeNotes.command(0), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(5)));
        Files.delete(work.resolve("BRIDGE.md"));
        quick.afterTask("t2", "y", f, "sess-2");
        waitFor(() -> Files.exists(work.resolve("BRIDGE.md")), Duration.ofSeconds(20));
        Thread.sleep(1000);                              // let it exit
        assertThat(quick.stopIn("y")).isEmpty();         // written: nothing to carry
    }

    @Test
    void notesRunIsStoppedAtItsLimit(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        NotesRunner n = new NotesRunner(props(FakeNotes.command(60_000), dir.resolve("out"), "BRIDGE.md",
                Duration.ofSeconds(2)));
        n.afterTask("t1", "x", new Folder(work.toString(), List.of(), null), "sess-1");
        waitFor(() -> Files.exists(work.resolve("BRIDGE.md")), Duration.ofSeconds(20));
        long before = ProcessHandle.current().children().count();
        waitFor(() -> ProcessHandle.current().children().count() < before, Duration.ofSeconds(10));
        assertThat(ProcessHandle.current().children().count()).isLessThan(before);
    }
}
