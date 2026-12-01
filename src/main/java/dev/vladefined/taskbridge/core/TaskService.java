package dev.vladefined.taskbridge.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import dev.vladefined.taskbridge.config.BridgeProperties;
import dev.vladefined.taskbridge.config.BridgeProperties.Folder;
import dev.vladefined.taskbridge.runner.ClaudeRunner;
import dev.vladefined.taskbridge.runner.NotesRunner;
import dev.vladefined.taskbridge.runner.RunResult;
import dev.vladefined.taskbridge.runner.StreamLog;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

/** The task lifecycle: PENDING -> (APPROVED -> RUNNING -> DONE|FAILED) | REJECTED | EXPIRED. */
@Service
public class TaskService {

    private static final Logger log = LoggerFactory.getLogger(TaskService.class);
    private static final String ID_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789";

    private final TaskRepository repo;
    private final TaskMessageRepository messages;
    private final dev.vladefined.taskbridge.access.FolderRegistry folders;
    private final BridgeProperties props;
    private final List<ApprovalChannel> channels;
    private final ClaudeRunner runner;
    private final NotesRunner notes;
    private final Clock clock;
    private final ObjectMapper json = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();
    // One task at a time: two Claude sessions continuing the same folder would collide.
    private final ExecutorService executor = Executors.newSingleThreadExecutor(
            r -> new Thread(r, "claude-runner"));

    public TaskService(TaskRepository repo, TaskMessageRepository messages,
                       dev.vladefined.taskbridge.access.FolderRegistry folders, BridgeProperties props,
                       List<ApprovalChannel> channels, ClaudeRunner runner, NotesRunner notes, Clock clock) {
        this.folders = folders;
        this.repo = repo;
        this.messages = messages;
        this.props = props;
        this.channels = channels;
        this.runner = runner;
        this.notes = notes;
        this.clock = clock;
        failInterrupted();
    }

    public Task submit(NewTask request) {
        String text = request.text() == null ? null : request.text().replace("\r\n", "\n");
        NewTask req = new NewTask(request.folder(), text, request.mode(), request.sessionId(),
                TaskValidator.cleanSender(request.sender()), request.extraTools(),
                request.effort() == null || request.effort().isBlank() ? null : request.effort().trim());
        TaskValidator.validate(req, props.maxTaskChars());
        Folder folder = folders.get(req.folder())
                .orElseThrow(() -> new IllegalArgumentException("unknown folder: " + req.folder()));
        // one-time tools: same rules as permanent ones; those the folder already has are dropped
        List<String> extra = dev.vladefined.taskbridge.access.AccessPolicy.checkTools(req.extraTools()).stream()
                .filter(t -> !folder.allowedTools().contains(t)).toList();

        Long context = req.mode() == RunMode.NEW ? null
                : runner.contextTokens(req.folder(), req.mode() == RunMode.RESUME ? req.sessionId()
                        : repo.lastSessionIn(req.folder()).orElse(null));
        Task task = new Task(newId(), req.folder(), req.mode(), req.sessionId(), req.text(), req.sender(),
                sha256(req.text()), TaskStatus.PENDING, null, clock.instant(), null, null,
                newToken(), null, null, null, false, null, null, extra.isEmpty() ? null : String.join(",", extra),
                context, req.effort());
        repo.insert(task);
        log.info("task {} received from '{}' for folder {}", task.id(), task.sender(), task.folder());
        for (ApprovalChannel ch : channels) {
            safely(() -> ch.requestApproval(task), ch, "requestApproval");
        }
        return task;
    }

    public Optional<Task> find(String id) {
        return repo.find(id);
    }

    /**
     * What the agent is doing / did: the last steps of its event stream.
     *
     * @param lastActivity when the stream file last changed (null if there is none yet)
     */
    public record Progress(Task task, List<String> steps, Instant lastActivity, long cursor,
                           List<TaskMessage> messages, StreamLog.Plan plan) {
    }

    public static final int PROGRESS_STEPS = 15;
    /** A message is refused if the agent made more steps than this since the caller's progress read. */
    public static final int MAX_STEPS_BEHIND = 3;
    /** A message nobody decided on in this time expires (the agent moves on; context goes stale). */
    public static final java.time.Duration MESSAGE_TTL = java.time.Duration.ofMinutes(10);

    public Optional<Progress> progress(String id) {
        return repo.find(id).map(t -> {
            List<TaskMessage> msgs = messages.findByTask(id);
            Path stream = stream(t);
            if (stream == null || !Files.isRegularFile(stream)) {
                return new Progress(t, List.of(), null, 0, msgs, StreamLog.Plan.NONE);
            }
            try {
                StreamLog.Snapshot s = StreamLog.snapshot(stream, PROGRESS_STEPS, json, inserts(msgs));
                return new Progress(t, s.steps(), Files.getLastModifiedTime(stream).toInstant(), s.cursor(), msgs,
                        StreamLog.plan(stream, json));
            } catch (IOException e) {
                log.warn("task {}: cannot read progress: {}", id, e.toString());
                return new Progress(t, List.of(), null, 0, msgs, StreamLog.Plan.NONE);
            }
        });
    }

    /**
     * Long poll: the progress as soon as it differs from the one the caller saw ({@code since},
     * a {@link #version} it got earlier), or after {@code wait} at the latest. The stream is
     * re-read only when the task's status, its stream's size or its messages changed, so
     * keep-alive lines cost a file stat and wake nobody.
     */
    public Optional<Progress> awaitProgress(String id, String since, java.time.Duration wait)
            throws InterruptedException {
        long deadline = System.nanoTime() + wait.toNanos();
        String seenKey = null;
        while (true) {
            Optional<Task> t = repo.find(id);
            if (t.isEmpty()) {
                return Optional.empty();
            }
            Path stream = stream(t.get());
            long size = stream == null ? -1 : stream.toFile().length();
            String key = t.get().status() + "|" + size + "|" + messages.findByTask(id).stream()
                    .map(m -> m.id() + ":" + m.status()).toList();
            if (!key.equals(seenKey)) {
                seenKey = key;
                Optional<Progress> p = progress(id);
                if (p.isEmpty() || since == null || !version(p.get()).equals(since)) {
                    return p;
                }
            }
            if (System.nanoTime() >= deadline) {
                return progress(id);
            }
            Thread.sleep(500);
        }
    }

    /** Changes when anything the caller is shown changes: status, steps, plan step, messages. */
    public static String version(Progress p) {
        String s = p.task().status() + "\n" + String.join("\n", p.steps()) + "\n" + p.plan().stepTitle()
                + "|" + p.plan().step() + "\n"
                + p.messages().stream().map(m -> m.id() + ":" + m.status()).toList();
        return Integer.toHexString(s.hashCode()) + Integer.toHexString(s.length());
    }

    private Path stream(Task t) {
        return switch (t.status()) {
            case RUNNING -> runner.runningStdout(t);
            case DONE, FAILED -> ClaudeRunner.sibling(t, ClaudeRunner.STDOUT_SUFFIX);
            default -> null;
        };
    }

    private static List<StreamLog.Insert> inserts(List<TaskMessage> msgs) {
        return msgs.stream().filter(m -> m.status() == MessageStatus.DELIVERED && m.deliveredOffset() != null)
                .map(m -> new StreamLog.Insert(m.deliveredOffset(), m.text())).toList();
    }

    /** The request cannot be accepted in the task's current state (HTTP 409). */
    public static class Conflict extends RuntimeException {
        private final int stepsBehind;

        public Conflict(String message, int stepsBehind) {
            super(message);
            this.stepsBehind = stepsBehind;
        }

        public int stepsBehind() {
            return stepsBehind;
        }
    }

    /**
     * A message for a running task. Accepted only if the caller has just looked at the
     * agent's progress: its cursor must be at most {@link #MAX_STEPS_BEHIND} steps old.
     * Then the owner is asked, with the agent's latest steps next to the text.
     */
    public TaskMessage submitMessage(String taskId, NewMessage request) {
        Task task = repo.find(taskId).orElseThrow(() -> new java.util.NoSuchElementException(taskId));
        String text = request.text() == null ? null : request.text().replace("\r\n", "\n");
        TaskValidator.validateText(text, props.maxTaskChars());
        if (request.cursor() == null) {
            throw new IllegalArgumentException("cursor is required: read GET /tasks/" + taskId
                    + "/progress first and send its cursor");
        }
        if (task.status() != TaskStatus.RUNNING) {
            throw new Conflict("task " + taskId + " is not running (status " + task.status()
                    + "); send a new task with mode continue instead", -1);
        }
        if (!runner.isLive(taskId)) {
            throw new Conflict("task " + taskId + " has answered and no longer takes messages; it is"
                    + " finishing. Wait for it to end, then send a new task with mode continue", -1);
        }
        Path stream = runner.runningStdout(task);
        int behind;
        List<String> since;
        List<String> recent;
        try {
            since = StreamLog.stepsAfter(stream, request.cursor(), json);
            behind = since == null ? Integer.MAX_VALUE : since.size();
            recent = StreamLog.snapshot(stream, 3, json, inserts(messages.findByTask(taskId))).steps();
        } catch (IOException e) {
            throw new IllegalStateException("cannot read the task's progress: " + e.getMessage());
        }
        if (behind > MAX_STEPS_BEHIND) {
            throw new Conflict("the agent moved on: " + (behind == Integer.MAX_VALUE ? "unknown" : behind)
                    + " new steps since your cursor; read progress again and decide whether the message"
                    + " still makes sense", behind);
        }
        TaskMessage m = new TaskMessage(newId(), taskId, text, TaskValidator.cleanSender(request.sender()),
                sha256(text), MessageStatus.PENDING, null, clock.instant(), null, null, newToken(), behind, null);
        messages.insert(m);
        log.info("message {} for task {} received from '{}' ({} steps behind)", m.id(), taskId, m.sender(), behind);
        for (ApprovalChannel ch : channels) {
            safely(() -> ch.requestMessageApproval(task, m, since, recent), ch, "requestMessageApproval");
        }
        return m;
    }

    @EventListener
    public void onMessageDecisionAttempt(MessageDecisionAttempt a) {
        decideMessage(a.messageId(), a.approve(), a.channel());
    }

    /** @return true if this call made the decision. An approved message is handed to the agent at once. */
    public boolean decideMessage(String id, boolean approve, String channel) {
        MessageStatus to = approve ? MessageStatus.APPROVED : MessageStatus.REJECTED;
        if (!messages.tryDecide(id, to, channel, clock.instant())) {
            return false;
        }
        TaskMessage m = messages.find(id).orElseThrow();
        log.info("message {} {} via {}", id, to, channel);
        if (approve) {
            long offset = runner.deliver(m.taskId(), m.text());
            if (offset >= 0) {
                messages.markDelivered(id, offset);
            } else {
                messages.markUndelivered(id, "task-finished", clock.instant());
            }
        }
        notifyMessage(messages.find(id).orElseThrow());
        return true;
    }

    private void notifyMessage(TaskMessage m) {
        Task t = repo.find(m.taskId()).orElse(null);
        if (t == null) {
            return;
        }
        log.info("message {} for task {}: {}", m.id(), m.taskId(), m.status());
        for (ApprovalChannel ch : channels) {
            safely(() -> ch.onMessageUpdated(t, m), ch, "onMessageUpdated");
        }
    }

    /** The task is over: messages still waiting can no longer reach the agent. */
    private void closeMessages(String taskId) {
        for (TaskMessage m : messages.findByTask(taskId)) {
            if ((m.status() == MessageStatus.PENDING || m.status() == MessageStatus.APPROVED)
                    && messages.markUndelivered(m.id(), "task-finished", clock.instant())) {
                notifyMessage(messages.find(m.id()).orElseThrow());
            }
        }
    }

    @EventListener
    public void onDecisionAttempt(DecisionAttempt a) {
        decide(a.taskId(), a.approve(), a.channel());
    }

    /** @return true if this call made the decision, false if the task was already decided. */
    public boolean decide(String id, boolean approve, String channel) {
        TaskStatus to = approve ? TaskStatus.APPROVED : TaskStatus.REJECTED;
        if (!repo.tryDecide(id, to, channel, clock.instant())) {
            return false;
        }
        Task decided = repo.find(id).orElseThrow();
        log.info("task {} {} via {}", id, to, channel);
        notifyDecided(decided);
        if (approve) {
            executor.submit(() -> run(id));
        }
        return true;
    }

    @Scheduled(fixedDelayString = "PT30S")
    public void expireStale() {
        Instant now = clock.instant();
        for (Task t : repo.findPendingCreatedBefore(now.minus(props.approvalTtl()))) {
            if (repo.tryDecide(t.id(), TaskStatus.EXPIRED, "timeout", now)) {
                log.info("task {} expired", t.id());
                notifyDecided(repo.find(t.id()).orElseThrow());
            }
        }
        for (TaskMessage m : messages.findPendingCreatedBefore(now.minus(MESSAGE_TTL))) {
            if (messages.tryDecide(m.id(), MessageStatus.EXPIRED, "timeout", now)) {
                notifyMessage(messages.find(m.id()).orElseThrow());
            }
        }
    }

    void run(String id) {
        if (!repo.markRunning(id)) {
            return;
        }
        Task task = repo.find(id).orElseThrow();
        // A notes run from an earlier task must not work in the folder alongside this one. If its
        // notes were not written, this task continues that session (even in "new" mode), so the
        // notes written after it cover both tasks.
        String carried = notes.stopIn(task.folder()).orElse(null);
        Task toRun = sessionToRun(task, carried);
        RunResult r;
        Folder folder = null;
        try {
            folder = folders.get(task.folder()).orElse(null);
            if (folder == null) {
                r = new RunResult(false, "Folder " + task.folder() + " was removed before the task ran", null, null);
            } else {
                r = runner.run(toRun, withExtraTools(folder, task));
            }
        } catch (RuntimeException e) {
            log.error("task {} crashed", id, e);
            r = new RunResult(false, "Bridge error: " + e.getMessage(), null, null);
        }
        // The DB and Telegram get a short version; the full output stays in a file on disk.
        Summary.Split split = Summary.split(r.text());
        String text = split.body();
        int max = props.maxResultChars();
        boolean truncated = text.length() > max;
        String shown = truncated ? text.substring(0, max) : text;
        repo.finish(id, r.ok() ? TaskStatus.DONE : TaskStatus.FAILED, shown, truncated,
                r.outputFile() == null ? null : r.outputFile().toString(), split.summary(), r.sessionId(),
                clock.instant());
        Task finished = repo.find(id).orElseThrow();
        closeMessages(id);
        for (ApprovalChannel ch : channels) {
            safely(() -> ch.onFinished(finished), ch, "onFinished");
        }
        // after the answer went out, in the background: record what was done in the notes file;
        // a failed task that carried unwritten notes still has them in its session
        if (r.ok() || carried != null) {
            notes.afterTask(id, task.folder(), folder, r.sessionId() != null ? r.sessionId() : carried,
                    ClaudeRunner.effort(props, task));
        }
    }

    /**
     * Which session the task really runs in. With notes on, "continue" means the bridge's own last
     * session in the folder (plain {@code --continue} would pick the newest session there, which
     * can be a notes run's copy). A session whose notes were not written is continued instead of
     * starting a new one; an explicitly named session is never replaced.
     */
    Task sessionToRun(Task t, String carried) {
        if (!notes.enabled() || t.mode() == RunMode.RESUME) {
            if (carried != null && t.mode() == RunMode.RESUME && !carried.equals(t.resumeSessionId())) {
                log.info("task {}: resumes another session; notes of session {} are not written", t.id(), carried);
            }
            return t;
        }
        String session = carried != null ? carried
                : t.mode() == RunMode.CONTINUE ? repo.lastSessionIn(t.folder()).orElse(null) : null;
        if (session == null) {
            return t;
        }
        if (carried != null) {
            log.info("task {}: continues session {}, whose notes were not written yet", t.id(), carried);
        }
        return new Task(t.id(), t.folder(), RunMode.RESUME, session, t.text(), t.sender(), t.sha256(),
                t.status(), t.decidedBy(), t.createdAt(), t.decidedAt(), t.telegramMessageId(),
                t.desktopToken(), t.result(), t.sessionId(), t.finishedAt(), t.resultTruncated(),
                t.outputPath(), t.summary(), t.extraTools(), t.contextTokens(), t.effort());
    }

    /** The folder's tools plus the ones approved for this task only. */
    static Folder withExtraTools(Folder f, Task t) {
        if (t.extraToolList().isEmpty()) {
            return f;
        }
        List<String> tools = new java.util.ArrayList<>(f.allowedTools());
        t.extraToolList().stream().filter(x -> !tools.contains(x)).forEach(tools::add);
        return new Folder(f.path(), List.copyOf(tools), f.timeout());
    }

    /** Never re-run something after a restart without asking again. */
    private void failInterrupted() {
        for (Task t : repo.findInterrupted()) {
            repo.finish(t.id(), TaskStatus.FAILED, "Interrupted by a bridge restart; not re-run.",
                    false, null, null, null, clock.instant());
        }
        for (TaskMessage m : messages.findOpen()) {
            messages.markUndelivered(m.id(), "bridge-restart", clock.instant());
        }
    }

    private void notifyDecided(Task task) {
        for (ApprovalChannel ch : channels) {
            safely(() -> ch.onDecided(task), ch, "onDecided");
        }
    }

    private static void safely(Runnable r, ApprovalChannel ch, String what) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("{}.{} failed: {}", ch.getClass().getSimpleName(), what, e.toString());
        }
    }

    private String newId() {
        StringBuilder sb = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            sb.append(ID_ALPHABET.charAt(random.nextInt(ID_ALPHABET.length())));
        }
        return sb.toString();
    }

    private String newToken() {
        byte[] b = new byte[32];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static String sha256(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
