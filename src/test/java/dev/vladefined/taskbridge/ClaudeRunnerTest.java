package dev.vladefined.taskbridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;

import dev.vladefined.taskbridge.config.BridgeProperties;
import dev.vladefined.taskbridge.config.BridgeProperties.Folder;
import dev.vladefined.taskbridge.core.RunMode;
import dev.vladefined.taskbridge.core.Task;
import dev.vladefined.taskbridge.core.TaskStatus;
import dev.vladefined.taskbridge.runner.ClaudeRunner;

class ClaudeRunnerTest {

    static final Folder FOLDER = new Folder("/tmp", List.of("Read", "Bash(git status:*)"), null);
    static final BridgeProperties PROPS = new BridgeProperties("0123456789abcdef0123456789abcdef",
            Duration.ofMinutes(5), Duration.ofMinutes(30), 3000, 3500, null, null,
            new BridgeProperties.Runner(List.of("claude"), Duration.ofMinutes(20), "outputs", Duration.ofDays(30), BridgeProperties.Runner.DEFAULT_SUMMARY_PROMPT), Map.of("x", FOLDER));
    final ClaudeRunner r = new ClaudeRunner(PROPS, new ObjectMapper());

    static Task task(RunMode mode, String session, String text) {
        return new Task("abc", "x", mode, session, text, "s", "0".repeat(64), TaskStatus.APPROVED, null,
                Instant.now(), null, null, null, null, null, null, false, null, null, null, null, null);
    }

    @Test
    void taskTextIsNeverACommandLineArgument() {
        String evil = "\" & del C:\\* & \"";
        List<String> cmd = r.buildCommand(task(RunMode.CONTINUE, null, evil), FOLDER);
        assertThat(cmd).doesNotContain(evil)
                .containsExactly("claude", "-p", "--output-format", "stream-json", "--verbose",
                        "--input-format", "stream-json", "--continue",
                        "--append-system-prompt", BridgeProperties.Runner.DEFAULT_SUMMARY_PROMPT,
                        "--allowedTools", "Read,Bash(git status:*)");
    }

    @Test
    void summaryPromptCannotCarryCmdMetacharacters() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new BridgeProperties.Runner(
                List.of("claude"), Duration.ofMinutes(1), "o", Duration.ZERO, "say \"hi\" & del"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void effortComesFromTheTaskElseFromTheBridge() {
        assertThat(r.buildCommand(task(RunMode.NEW, null, "x"), FOLDER)).doesNotContain("--effort");
        BridgeProperties high = new BridgeProperties(PROPS.hmacSecret(), PROPS.maxClockSkew(), PROPS.approvalTtl(),
                3000, 3500, null, null, new BridgeProperties.Runner(List.of("claude"), Duration.ofMinutes(20),
                        "outputs", Duration.ofDays(30), "", Duration.ofMinutes(5), Duration.ofHours(2),
                        Duration.ofSeconds(30), "", Duration.ofMinutes(10), "high"), PROPS.folders());
        ClaudeRunner withDefault = new ClaudeRunner(high, new ObjectMapper());
        assertThat(withDefault.buildCommand(task(RunMode.NEW, null, "x"), FOLDER)).containsSequence("--effort", "high");
        Task t = task(RunMode.NEW, null, "x");
        Task low = new Task(t.id(), t.folder(), t.mode(), null, t.text(), t.sender(), t.sha256(), t.status(), null,
                t.createdAt(), null, null, null, null, null, null, false, null, null, null, null, "low");
        assertThat(withDefault.buildCommand(low, FOLDER)).containsSequence("--effort", "low");
    }

    @Test
    void unknownBridgeEffortIsRefused() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new BridgeProperties.Runner(List.of("claude"),
                Duration.ofMinutes(1), "o", Duration.ZERO, "", Duration.ofMinutes(5), Duration.ofHours(2),
                Duration.ofSeconds(30), "", Duration.ofMinutes(10), "ultra"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void resumePassesTheSessionId() {
        assertThat(r.buildCommand(task(RunMode.RESUME, "abc-123", "x"), FOLDER))
                .containsSequence("--resume", "abc-123");
    }

    @Test
    void missingFolderIsReported() {
        var res = new ClaudeRunner(PROPS, new ObjectMapper()).run(task(RunMode.NEW, null, "x"),
                new Folder("/definitely/not/here", List.of(), null));
        assertThat(res.ok()).isFalse();
        assertThat(res.text()).contains("does not exist");
    }

    static ClaudeRunner fakeRunner(Path dir, int steps, long stepMillis) {
        BridgeProperties props = new BridgeProperties(PROPS.hmacSecret(), PROPS.maxClockSkew(),
                PROPS.approvalTtl(), 3000, 3500, null, null,
                new BridgeProperties.Runner(FakeClaude.command(steps, stepMillis), Duration.ofSeconds(60),
                        dir.resolve("out").toString(), Duration.ofDays(30), ""), PROPS.folders());
        return new ClaudeRunner(props, new ObjectMapper());
    }

    static ClaudeRunner limitedRunner(Path dir, List<String> command, Duration total, Duration idle,
                                      Duration backgroundIdle, Duration exitGrace) {
        BridgeProperties props = new BridgeProperties(PROPS.hmacSecret(), PROPS.maxClockSkew(),
                PROPS.approvalTtl(), 3000, 3500, null, null,
                new BridgeProperties.Runner(command, total, dir.resolve("out").toString(), Duration.ofDays(30), "",
                        idle, backgroundIdle, exitGrace, "", Duration.ofMinutes(10), ""), PROPS.folders());
        return new ClaudeRunner(props, new ObjectMapper());
    }

    @Test
    void silentAgentIsStoppedByTheIdleLimit(@TempDir Path dir) {
        long t0 = System.nanoTime();
        var res = limitedRunner(dir, FakeClaude.command(1, 20_000), Duration.ofMinutes(5), Duration.ofSeconds(2),
                Duration.ofMinutes(5), Duration.ofSeconds(30))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isFalse();
        assertThat(res.text()).contains("No output for 2 s", "idle limit");
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void backgroundCommandsMayBeSilentLonger(@TempDir Path dir) {
        // 4 s of silence while a background command runs: longer than the idle limit (2 s),
        // shorter than the background limit
        var res = limitedRunner(dir, FakeClaude.command(1, 50, 4_000, 0), Duration.ofMinutes(5),
                Duration.ofSeconds(2), Duration.ofSeconds(30), Duration.ofSeconds(30))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isTrue();
        assertThat(res.text()).isEqualTo("done: x");
        assertThat(res.outputFile().resolveSibling("abc.log.txt")).content()
                .contains("⏳ Moved to the background", "⏹ Background command \"long job\" completed");
    }

    @Test
    void processThatDoesNotExitAfterAnsweringIsStoppedButKeepsItsAnswer(@TempDir Path dir) {
        long t0 = System.nanoTime();
        var res = limitedRunner(dir, FakeClaude.command(1, 50, 0, 60_000), Duration.ofMinutes(5),
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofSeconds(1))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isTrue();
        assertThat(res.text()).isEqualTo("done: x");
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(20));
    }

    @Test
    void agentIsAskedToStopWhatItLeftInTheBackground(@TempDir Path dir) throws Exception {
        // answered with a background command still running: the bridge asks once, the agent
        // stops it and the process exits at once; its reply stays out of the result
        long t0 = System.nanoTime();
        var res = limitedRunner(dir, FakeClaude.command(1, 50, 0, 0, "leftover"), Duration.ofMinutes(5),
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofSeconds(30))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isTrue();
        assertThat(res.text()).isEqualTo("done: x");
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(20));
        assertThat(res.outputFile().resolveSibling("abc.log.txt")).content()
                .contains("The bridge asked the agent", "\"server\"");
    }

    @Test
    void whatTheAgentKeepsRunsUnderTheBackgroundLimit(@TempDir Path dir) {
        // the agent keeps the command: the background limit (2 s here) stops it later, the
        // answer is kept, and the run is not ok because the kept command was cut off
        var res = limitedRunner(dir, FakeClaude.command(1, 50, 0, 0, "keep"), Duration.ofMinutes(5),
                Duration.ofMinutes(5), Duration.ofSeconds(2), Duration.ofSeconds(1))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isFalse();
        assertThat(res.text()).startsWith("done: x").doesNotContain("keeping the server")
                .contains("[bridge] No output for 2 s while background commands were running after the agent had answered");
    }

    @Test
    void whatTheAgentKeepsCanStillBeStoppedByAMessage(@TempDir Path dir) throws Exception {
        // the agent answered and kept a server: the task stays open for messages, so the owner
        // can still tell it to stop the server, and the run then ends without waiting for a limit
        ClaudeRunner runner = limitedRunner(dir, FakeClaude.command(1, 50, 0, 0, "keepstop"),
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofSeconds(1));
        Task t = task(RunMode.NEW, null, "x");
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        var future = pool.submit(() -> runner.run(t, new Folder(dir.toString(), List.of(), null)));
        Path stream = runner.runningStdout(t);
        long until = System.currentTimeMillis() + 20_000;
        while (!(Files.exists(stream) && Files.readString(stream).contains("keeping the server"))) {
            assertThat(System.currentTimeMillis()).isLessThan(until);
            Thread.sleep(50);
        }
        assertThat(runner.isLive("abc")).isTrue();
        assertThat(runner.deliver("abc", "stop the server")).isPositive();

        var res = future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(res.ok()).isTrue();
        assertThat(res.text()).startsWith("done: x").contains("stopped on request: stop the server")
                .doesNotContain("keeping the server");
    }

    @Test
    void agentThatDoesNotReplyIsStoppedByTheBackgroundLimit(@TempDir Path dir) {
        var res = limitedRunner(dir, FakeClaude.command(1, 50, 0, 0, "deaf"), Duration.ofMinutes(5),
                Duration.ofMinutes(5), Duration.ofSeconds(2), Duration.ofSeconds(1))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isFalse();
        assertThat(res.text()).startsWith("done: x").contains("[bridge] No output for 2 s");
    }

    @Test
    void totalLimitAfterTheAnswerKeepsTheAnswer(@TempDir Path dir) {
        var res = limitedRunner(dir, FakeClaude.command(1, 50, 0, 0, "keep"), Duration.ofSeconds(3),
                Duration.ofMinutes(5), Duration.ofMinutes(5), Duration.ofSeconds(1))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isFalse();
        assertThat(res.text()).startsWith("done: x").contains("[bridge] Timed out after 3 s (total limit)");
    }

    @Test
    void cleanupMessageNamesTheCommandsAndTheLimit() {
        String m = ClaudeRunner.cleanupMessage(List.of("dev server", "monitor"), Duration.ofMinutes(40),
                Duration.ofHours(2));
        assertThat(m).contains("\"dev server\"; \"monitor\"", "in at most 40 min", "warning");
    }

    @Test
    void totalLimitStillApplies(@TempDir Path dir) {
        var res = limitedRunner(dir, FakeClaude.command(50, 500), Duration.ofSeconds(3), Duration.ofMinutes(5),
                Duration.ofMinutes(5), Duration.ofSeconds(30))
                .run(task(RunMode.NEW, null, "x"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isFalse();
        assertThat(res.text()).contains("Timed out after 3 s (total limit)");
    }

    @Test
    void textArrivesThroughStdinAndTheRunEndsAfterTheAnswer(@TempDir Path dir) throws Exception {
        // FakeClaude keeps reading stdin after its answer: the run only ends because the
        // runner closes stdin once it sees the result event.
        var res = fakeRunner(dir, 2, 50)
                .run(task(RunMode.NEW, null, "hello & goodbye"), new Folder(dir.toString(), List.of(), null));
        assertThat(res.ok()).isTrue();
        assertThat(res.text()).isEqualTo("done: hello & goodbye");
        assertThat(res.sessionId()).isEqualTo("fake-1");
        // full result saved as <output-dir>/<folder>/<session id>/<task id>.txt, nothing left in _running
        Path session = dir.resolve("out").resolve("x").resolve("fake-1").toAbsolutePath();
        assertThat(res.outputFile()).isEqualTo(session.resolve("abc.txt"));
        assertThat(session.resolve("abc.stdout.json")).exists();
        assertThat(session.resolve("abc.log.txt")).content().contains("→ Bash(step 1)", "Claude: done: hello");
        assertThat(dir.resolve("out").resolve("x").resolve("_running")).isEmptyDirectory();
        assertThat(Files.readString(res.outputFile())).isEqualTo("done: hello & goodbye");
    }

    @Test
    void messageDeliveredDuringTheRunReachesTheSameSession(@TempDir Path dir) throws Exception {
        ClaudeRunner runner = fakeRunner(dir, 6, 300);
        Task t = task(RunMode.NEW, null, "count");
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        var future = pool.submit(() -> runner.run(t, new Folder(dir.toString(), List.of(), null)));
        // (stdin closing rule itself: see inputStaysOpenUntilTheLastMessageIsAnswered)
        Path stream = runner.runningStdout(t);
        long until = System.currentTimeMillis() + 20_000;
        while (!(runner.isLive("abc") && Files.exists(stream) && Files.readString(stream).contains("step 1"))) {
            assertThat(System.currentTimeMillis()).isLessThan(until);
            Thread.sleep(50);
        }
        long offset = runner.deliver("abc", "also say hi");
        assertThat(offset).isPositive();

        var res = future.get(30, java.util.concurrent.TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(res.text()).isEqualTo("done: count | with: also say hi");
        Path log = res.outputFile().resolveSibling("abc.log.txt");
        assertThat(log).content().contains("✉ Message from the caller (approved): also say hi", "Claude: got: also say hi");
        // after the run nothing can be delivered any more
        assertThat(runner.isLive("abc")).isFalse();
        assertThat(runner.deliver("abc", "too late")).isEqualTo(-1);
    }

    @Test
    void inputStaysOpenUntilTheLastMessageIsAnswered(@TempDir Path dir) throws Exception {
        ObjectMapper json = new ObjectMapper();
        Path stream = dir.resolve("s.stdout.json");
        Files.writeString(stream, "");
        var stdin = new java.io.ByteArrayOutputStream();
        var session = new ClaudeRunner.LiveSession(stdin, stream);
        var watcher = new ClaudeRunner.ResultWatcher(stream);
        assertThat(session.send("the task", json)).isZero();
        Files.writeString(stream, "{\"type\":\"assistant\",\"message\":{\"content\":[]}}\n",
                java.nio.file.StandardOpenOption.APPEND);
        assertThat(watcher.lastResultOffset(json)).isEqualTo(-1);

        // the agent answers; a message is sent after that answer was written, before the bridge reacted
        long resultAt = Files.size(stream);
        Files.writeString(stream, "{\"type\":\"result\",\"result\":\"first\"}\n", java.nio.file.StandardOpenOption.APPEND);
        assertThat(session.send("one more thing", json)).isGreaterThan(resultAt);
        assertThat(watcher.lastResultOffset(json)).isEqualTo(resultAt);
        assertThat(session.closeIfAnsweredAfterLastMessage(resultAt)).isFalse();   // not answered yet
        assertThat(session.isClosed()).isFalse();

        // the answer to that message closes stdin; later messages are refused
        long secondAt = Files.size(stream);
        Files.writeString(stream, "{\"type\":\"result\",\"result\":\"second\"}\n", java.nio.file.StandardOpenOption.APPEND);
        assertThat(watcher.lastResultOffset(json)).isEqualTo(secondAt);
        assertThat(session.closeIfAnsweredAfterLastMessage(secondAt)).isTrue();
        assertThat(session.send("too late", json)).isEqualTo(-1);
        assertThat(stdin.toString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("\"content\":\"the task\"", "\"content\":\"one more thing\"").doesNotContain("too late");
    }

    @Test
    void sessionIdFromOutputCannotEscapeTheOutputFolder() {
        assertThat(ClaudeRunner.sessionDir("3f2c9a1e-1b2c-4d5e-8f90-1234567890ab"))
                .isEqualTo("3f2c9a1e-1b2c-4d5e-8f90-1234567890ab");
        assertThat(ClaudeRunner.sessionDir("..\\..\\Windows")).isEqualTo("_failed");
        assertThat(ClaudeRunner.sessionDir("../x")).isEqualTo("_failed");
        assertThat(ClaudeRunner.sessionDir(null)).isEqualTo("_failed");
    }
}
