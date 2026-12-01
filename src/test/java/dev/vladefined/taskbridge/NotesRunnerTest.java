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
                        notesTimeout, ""), p.folders());
    }

    static void waitFor(java.util.function.BooleanSupplier cond, Duration limit) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        while (!cond.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(50);
        }
    }

    @Test
    void notesRunUsesTheEffortItsTaskRanWith(@TempDir Path dir) {
        NotesRunner n = new NotesRunner(props(List.of("claude"), dir, "BRIDGE.md", Duration.ofMinutes(10)));
        assertThat(n.buildCommand("s-1", "xhigh")).containsSequence("--effort", "xhigh");
        assertThat(n.buildCommand("s-1", "--bad")).doesNotContain("--effort");
    }

    @Test
    void notesRunResumesACopyAndMayEditOnlyTheNotesFile(@TempDir Path dir) {
        NotesRunner n = new NotesRunner(props(List.of("claude"), dir, "BRIDGE.md", Duration.ofMinutes(10)));
        assertThat(n.buildCommand("1b2c-3d", null)).containsExactly("claude", "-p", "--resume", "1b2c-3d",
                "--fork-session", "--output-format", "json",
                "--append-system-prompt", NotesRunner.readNotesHint("BRIDGE.md"), "--allowedTools", "Read,Grep,Glob,Edit(./BRIDGE.md),Write(./BRIDGE.md)");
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
        n.afterTask("t1", "x", new Folder(work.toString(), List.of(), null), "sess-1", null);
        Path notes = work.resolve("BRIDGE.md");
        // the file is created before it is written: wait for the content, not for the file
        waitFor(() -> notes.toFile().length() > 0, Duration.ofSeconds(20));
        waitFor(() -> Files.exists(dir.resolve("out/x/_notes/t1.txt")), Duration.ofSeconds(5));
        assertThat(Files.readString(notes)).contains("update BRIDGE.md", "do not commit");
    }

    @Test
    void offOrWithoutASessionNothingRuns(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        Folder f = new Folder(work.toString(), List.of(), null);
        new NotesRunner(props(FakeNotes.command(0), dir.resolve("out"), "", Duration.ofMinutes(1)))
                .afterTask("t1", "x", f, "sess-1", null);
        NotesRunner on = new NotesRunner(props(FakeNotes.command(0), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(1)));
        on.afterTask("t2", "x", f, null, null);
        on.afterTask("t3", "x", f, "bad id & del", null);
        Thread.sleep(1500);
        assertThat(work.resolve("BRIDGE.md")).doesNotExist();
    }

    @Test
    void aNewTaskStopsTheNotesRunInItsFolder(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        NotesRunner n = new NotesRunner(props(FakeNotes.command(60_000), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(5)));
        n.afterTask("t1", "x", new Folder(work.toString(), List.of(), null), "sess-1", null);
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
        slow.afterTask("t1", "x", f, "sess-1", null);
        waitFor(() -> Files.exists(work.resolve("BRIDGE.md")), Duration.ofSeconds(20));
        assertThat(slow.stopIn("x")).contains("sess-1");
        assertThat(slow.stopIn("x")).isEmpty();          // handed over once

        NotesRunner quick = new NotesRunner(props(FakeNotes.command(0), dir.resolve("out"), "BRIDGE.md",
                Duration.ofMinutes(5)));
        Files.delete(work.resolve("BRIDGE.md"));
        quick.afterTask("t2", "y", f, "sess-2", null);
        waitFor(() -> Files.exists(work.resolve("BRIDGE.md")), Duration.ofSeconds(20));
        Thread.sleep(1000);                              // let it exit
        assertThat(quick.stopIn("y")).isEmpty();         // written: nothing to carry
    }

    @Test
    void notesCostIsReadFromTheJsonOutput(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("o.txt");
        Files.writeString(out, "warning: something\n{\"type\":\"result\",\"total_cost_usd\":0.4213,\"num_turns\":3,"
                + "\"usage\":{\"cache_read_input_tokens\":150000,\"cache_creation_input_tokens\":2000}}\n");
        assertThat(NotesRunner.cost(out)).isEqualTo(", cost $0.42, 3 turns, cache read 150000, cache write 2000");
        Files.writeString(out, "not json");
        assertThat(NotesRunner.cost(out)).isEmpty();
        assertThat(NotesRunner.cost(dir.resolve("missing.txt"))).isEmpty();
    }

    @Test
    void contextOfASessionIsItsLastTurnsUsage(@TempDir Path dir) throws Exception {
        Path sess = Files.createDirectories(dir.resolve("out").resolve("x").resolve("sess-1"));
        Files.writeString(sess.resolve("t1.stdout.json"),
                "{\"type\":\"assistant\",\"message\":{\"usage\":{\"input_tokens\":2,\"cache_read_input_tokens\":1000,\"cache_creation_input_tokens\":10}}}\n"
                + "{\"type\":\"user\",\"message\":{}}\n"
                + "{\"type\":\"assistant\",\"message\":{\"usage\":{\"input_tokens\":5,\"cache_read_input_tokens\":150000,\"cache_creation_input_tokens\":30000}}}\n"
                + "{\"type\":\"result\",\"total_cost_usd\":1.0}\n");
        ClaudeRunner r = new ClaudeRunner(props(List.of("claude"), dir.resolve("out"), "", Duration.ofMinutes(1)),
                new ObjectMapper());
        assertThat(r.contextTokens("x", "sess-1")).isEqualTo(180_005L);
        assertThat(r.contextTokens("x", "other")).isNull();
        assertThat(r.contextTokens("x", "..\\..")).isNull();
        assertThat(r.contextTokens("x", null)).isNull();
    }

    @Test
    void notesRunIsStoppedAtItsLimit(@TempDir Path dir) throws Exception {
        Path work = Files.createDirectories(dir.resolve("work"));
        NotesRunner n = new NotesRunner(props(FakeNotes.command(60_000), dir.resolve("out"), "BRIDGE.md",
                Duration.ofSeconds(2)));
        n.afterTask("t1", "x", new Folder(work.toString(), List.of(), null), "sess-1", null);
        waitFor(() -> Files.exists(work.resolve("BRIDGE.md")), Duration.ofSeconds(20));
        long before = ProcessHandle.current().children().count();
        waitFor(() -> ProcessHandle.current().children().count() < before, Duration.ofSeconds(10));
        assertThat(ProcessHandle.current().children().count()).isLessThan(before);
    }
}
