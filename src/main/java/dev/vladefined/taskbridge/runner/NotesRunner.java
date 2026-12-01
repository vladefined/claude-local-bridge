package dev.vladefined.taskbridge.runner;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import dev.vladefined.taskbridge.config.BridgeProperties;
import dev.vladefined.taskbridge.config.BridgeProperties.Folder;
import jakarta.annotation.PreDestroy;

/**
 * After a task ended well, records what was done in the folder's notes file (BRIDGE.md),
 * so later tasks, which start in a fresh session, do not have to rediscover it.
 *
 * <p>Runs in the background, after the result has gone out: it never delays the answer or the
 * next task. It resumes a <em>copy</em> of the task's session ({@code --fork-session}), so the
 * original session is left as it was, and the agent may read anything but change only the
 * notes file. A new task in the same folder stops a notes run that has not finished, so two
 * agents never work in one folder at once; {@link #stopIn} then returns that task's session,
 * and the new task continues it, so the notes written after the new task cover both.
 */
@Component
public class NotesRunner {

    private static final Logger log = LoggerFactory.getLogger(NotesRunner.class);
    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private final BridgeProperties props;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "notes-runner");
        t.setDaemon(true);
        return t;
    });
    // All maps below are guarded by {@code this}.
    /** Running notes process per folder name. */
    private final Map<String, Process> running = new HashMap<>();
    /** Per folder: the session whose notes are queued or running and not yet written. */
    private final Map<String, String> unwritten = new HashMap<>();
    /** Counts tasks started per folder; a queued notes run is dropped if a task started after it. */
    private final Map<String, Long> started = new HashMap<>();

    public NotesRunner(BridgeProperties props) {
        this.props = props;
    }

    /** Added to every task's system prompt when notes are on. No characters cmd.exe treats specially. */
    public static String readNotesHint(String file) {
        return file + " in the current folder, if it exists, holds notes from earlier runs of this bridge "
                + "in this folder: what was done, where and how. Read it before you start. Do not commit it.";
    }

    static String prompt(String file) {
        return "[bridge] The task is finished and the user already has your answer. Now update " + file
                + " in the current folder (create it if it does not exist). It holds notes for later runs of "
                + "this bridge here, which start in a fresh session without this conversation. Record what "
                + "the tasks in this conversation did that the file does not have yet, where (files, classes, "
                + "commands), how to build, test or deploy if you learned it, and pitfalls you hit. Keep the "
                + "file short and current: merge with what is already there, remove what is now outdated, "
                + "do not repeat CLAUDE.md, write no secrets. It is knowledge for future work, not a history: keep "
                + "no list or log of runs. Change no other file and do not commit. "
                + "Reply with one line.";
    }

    public boolean enabled() {
        String f = props.runner().notesFile();
        return f != null && !f.isEmpty();
    }

    /** @param effort the level the task ran with (null: none), so the session's cache is reused */
    public List<String> buildCommand(String sessionId, String effort) {
        String file = props.runner().notesFile();
        List<String> cmd = new ArrayList<>(props.runner().command());
        cmd.add("-p");
        cmd.add("--resume");
        cmd.add(sessionId);
        cmd.add("--fork-session");
        cmd.add("--output-format");
        cmd.add("json");          // one JSON object at the end, with the run's cost
        // same system prompt as the task, so the conversation is read from the prompt cache
        String appended = ClaudeRunner.appendedPrompt(props);
        if (!appended.isBlank()) {
            cmd.add("--append-system-prompt");
            cmd.add(appended);
        }
        if (effort != null && BridgeProperties.Runner.EFFORTS.contains(effort)) {
            cmd.add("--effort");
            cmd.add(effort);
        }
        cmd.add("--allowedTools");
        cmd.add(String.join(",", "Read", "Grep", "Glob", "Edit(./" + file + ")", "Write(./" + file + ")"));
        return cmd;
    }

    /** Starts the notes run for a task that ended well, in the background; returns at once. */
    public void afterTask(String taskId, String folderName, Folder folder, String sessionId, String effort) {
        // the id goes on the command line, which cmd.exe re-parses: only a plain id
        if (!enabled() || sessionId == null || folder == null || !SESSION_ID.matcher(sessionId).matches()) {
            return;
        }
        long generation;
        synchronized (this) {
            generation = started.getOrDefault(folderName, 0L);
            unwritten.put(folderName, sessionId);
        }
        executor.submit(() -> run(taskId, folderName, folder, sessionId, effort, generation));
    }

    /**
     * A new task is about to start in this folder: stop a notes run there. Returns the session
     * whose notes were not written (stopped, or still queued), which the new task should continue.
     */
    public Optional<String> stopIn(String folderName) {
        Process p;
        String session;
        synchronized (this) {
            started.merge(folderName, 1L, Long::sum);
            p = running.remove(folderName);
            session = unwritten.remove(folderName);
        }
        if (p != null && p.isAlive()) {
            log.info("stopping the notes run in {}: a new task starts there and continues its session",
                    folderName);
            ClaudeRunner.kill(p);
        }
        return Optional.ofNullable(session);
    }

    void run(String taskId, String folderName, Folder folder, String sessionId, String effort, long generation) {
        Path dir = Path.of(folder.path());
        Path outDir = Path.of(props.runner().outputDir()).toAbsolutePath().resolve(folderName).resolve("_notes");
        Process p;
        synchronized (this) {
            if (started.getOrDefault(folderName, 0L) != generation) {
                log.info("task {}: notes skipped, a newer task already started in {}", taskId, folderName);
                return;
            }
            try {
                Files.createDirectories(outDir);
                p = new ProcessBuilder(buildCommand(sessionId, effort)).directory(dir.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(outDir.resolve(taskId + ".txt").toFile())
                        .start();
            } catch (IOException e) {
                log.warn("task {}: could not start the notes run: {}", taskId, e.toString());
                return;
            }
            running.put(folderName, p);
        }
        try (OutputStream in = p.getOutputStream()) {
            in.write(prompt(props.runner().notesFile()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("task {}: could not pass the notes prompt: {}", taskId, e.toString());
        }
        boolean finished = false;
        try {
            Duration limit = props.runner().notesTimeout();
            if (!p.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("task {}: notes run took longer than {}; stopped", taskId, limit);
                ClaudeRunner.kill(p);
            } else {
                finished = true;
                log.info("task {}: notes run ended with exit code {}{}", taskId, p.exitValue(),
                        cost(outDir.resolve(taskId + ".txt")));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ClaudeRunner.kill(p);
        } finally {
            synchronized (this) {
                // still ours (not stopped by a new task): this session's notes are settled
                if (running.remove(folderName, p) && finished) {
                    unwritten.remove(folderName, sessionId);
                }
            }
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** ", cost $0.42, 3 turns" from the run's JSON output, or "" if it has none. */
    public static String cost(Path out) {
        try {
            String text = Files.readString(out, StandardCharsets.UTF_8).strip();
            int start = text.lastIndexOf("\n{");
            var n = JSON.readTree(start < 0 ? text : text.substring(start + 1));
            if (!n.has("total_cost_usd")) {
                return "";
            }
            var u = n.path("usage");
            return String.format(java.util.Locale.ROOT, ", cost $%.2f, %d turns, cache read %d, cache write %d",
                    n.path("total_cost_usd").asDouble(), n.path("num_turns").asInt(),
                    u.path("cache_read_input_tokens").asLong(), u.path("cache_creation_input_tokens").asLong());
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    @PreDestroy
    synchronized void shutdown() {
        running.values().forEach(ClaudeRunner::kill);
        executor.shutdownNow();
    }
}
