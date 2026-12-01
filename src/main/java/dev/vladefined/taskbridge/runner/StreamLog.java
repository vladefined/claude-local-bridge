package dev.vladefined.taskbridge.runner;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.vladefined.taskbridge.core.Summary;

/**
 * Reads Claude Code's {@code --output-format stream-json} output: one JSON event per
 * line (system init, assistant messages with text and tool calls, tool results, and a
 * {@code result} event at the end of every turn).
 *
 * <p>Everything here is read line by line from the file on disk; the whole stream is
 * never held in memory. Text taken from events is shown as plain text only.
 *
 * <p>Positions in the stream are byte offsets. A <em>cursor</em> is the offset just
 * after the last complete line; messages added during the run are placed in progress
 * and in the log at the offset where they were handed to the agent.
 */
public final class StreamLog {

    /** Longest single step / tool input shown in progress. */
    static final int STEP_CHARS = 300;
    /** How much of each tool result goes into the readable log. */
    static final int TOOL_RESULT_CHARS = 1500;
    /** Progress reads only the end of a running stream. */
    static final int TAIL_BYTES = 512 * 1024;
    /** Counting steps after a cursor reads at most this much; more means "far behind". */
    static final int SINCE_MAX_BYTES = 4 * 1024 * 1024;

    private StreamLog() {
    }

    /** The final answer. With several turns (messages added after an answer) the answers are joined. */
    public record Final(String result, boolean isError, String sessionId) {
    }

    /** A message handed to the agent at {@code offset} in the stream. */
    public record Insert(long offset, String text, boolean fromBridge) {
        public Insert(long offset, String text) {
            this(offset, text, false);
        }
    }

    /**
     * The agent's own plan: the stages from its last {@code PLAN:} line and the stage named by its
     * last {@code STEP:} line after that. {@code step} is that stage's position in the plan (from 1),
     * or null if there is no current stage or its name is not in the plan. Empty if no plan.
     */
    public record Plan(List<String> stages, Integer step, String stepTitle) {
        public static final Plan NONE = new Plan(List.of(), null, null);
    }

    private static final java.util.regex.Pattern PLAN_LINE =
            java.util.regex.Pattern.compile("(?i)^\\W*PLAN\\W*:[*_\\s]*(.*)$");
    private static final java.util.regex.Pattern STEP_LINE =
            java.util.regex.Pattern.compile("(?i)^\\W*STEP(?:\\s+(\\d{1,3}))?(?:\\s*[).][\\s:*_]*|\\W*[:\\-–—][*_\\s]*)(.*)$");
    private static final java.util.regex.Pattern NUMBERED =
            java.util.regex.Pattern.compile("^\\s*(?:[-*]\\s*)?\\d{1,3}[.)]\\s+(.+)$");
    private static final java.util.regex.Pattern BULLET =
            java.util.regex.Pattern.compile("^\\s*[-*•]\\s+\\S.*$");
    private static final int MAX_STAGES = 30;

    /**
     * Reads the plan the agent announced in its messages: a line {@code PLAN: a; b; c} (or
     * {@code PLAN:} followed by a list), then {@code STEP: <stage name>} lines as it goes.
     * The agent numbers them ({@code 1.}, {@code STEP 2:}); the numbers are removed from the
     * text and only used to find the current stage (by name when there is no number).
     * A new {@code PLAN:} replaces the old one and resets the current step.
     */
    public static Plan plan(Path stdout, ObjectMapper json) throws IOException {
        if (!Files.isRegularFile(stdout)) {
            return Plan.NONE;
        }
        List<String> stages = new ArrayList<>();
        String[] title = {null};
        Integer[] number = {null};
        forEachLine(stdout, 0, true, (offset, line) -> {
            String upper = line.toUpperCase(java.util.Locale.ROOT);
            if (!upper.contains("PLAN") && !upper.contains("STEP")) {
                return;
            }
            JsonNode n = parse(line, json);
            if (n == null || !"assistant".equals(n.path("type").asText())) {
                return;
            }
            for (JsonNode c : content(n)) {
                if (!"text".equals(c.path("type").asText(""))) {
                    continue;
                }
                boolean listing = false;
                for (String l : c.path("text").asText("").split("\\R")) {
                    var pm = PLAN_LINE.matcher(l);
                    var sm = STEP_LINE.matcher(l);
                    var nm = NUMBERED.matcher(l);
                    if (pm.matches()) {
                        stages.clear();
                        title[0] = null;
                        number[0] = null;
                        // "a; b; c", or inline "1) a 2) b 3) c" / "1. a, 2. b" without semicolons
                        String inline = pm.group(1);
                        String[] parts = inline.contains(";") ? inline.split(";")
                                : inline.split("(?:^|[,\\s]+)\\d{1,3}[.)]\\s+");
                        for (String part : parts) {
                            addStage(stages, part);
                        }
                        listing = true;
                    } else if (sm.matches()) {
                        number[0] = sm.group(1) == null ? null : Integer.valueOf(sm.group(1));
                        String t = sm.group(2).replaceAll("[*_\\s]+$", "").strip();
                        title[0] = t.isEmpty() ? null : cut(t, STEP_CHARS);
                        listing = false;
                    } else if (listing && (nm.matches() || BULLET.matcher(l).matches())) {
                        if (!nm.matches()) {
                            addStage(stages, l.replaceFirst("^\\s*[-*•]\\s+", ""));
                            continue;
                        }
                        addStage(stages, nm.group(1));
                    } else if (!l.isBlank()) {
                        listing = false;
                    }
                }
            }
        });
        if (stages.isEmpty() && title[0] == null) {
            return Plan.NONE;
        }
        Integer step = number[0] != null && number[0] >= 1 && number[0] <= stages.size() ? number[0] : null;
        for (int i = 0; step == null && title[0] != null && i < stages.size(); i++) {
            if (norm(stages.get(i)).equals(norm(title[0]))) {
                step = i + 1;
                break;
            }
        }
        return new Plan(List.copyOf(stages), step, title[0]);
    }

    private static String norm(String s) {
        return s.toLowerCase(java.util.Locale.ROOT).replaceAll("[\\p{Punct}\\s]+", " ").strip();
    }

    private static void addStage(List<String> stages, String part) {
        var nm = NUMBERED.matcher(part);
        String s = (nm.matches() ? nm.group(1) : part).replaceAll("[*_\\s]+$", "").strip();
        if (!s.isEmpty() && stages.size() < MAX_STAGES) {
            stages.add(cut(s, STEP_CHARS));
        }
    }

    /** The last steps and the cursor they end at. */
    public record Snapshot(List<String> steps, long cursor) {
    }

    /**
     * All {@code result} events, joined. There is more than one when the agent answered,
     * then went on after a background command finished. Only the last answer keeps its
     * {@code SUMMARY:} line; one in an earlier answer was written before the work was done.
     */
    /** Tokens in context at the last assistant turn of this log, or null if it has none. */
    public static Long contextTokens(Path stdout, ObjectMapper json) throws IOException {
        Long last = null;
        try (var lines = java.nio.file.Files.lines(stdout, java.nio.charset.StandardCharsets.UTF_8)) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (!line.contains("\"assistant\"") || !line.contains("\"usage\"")) {
                    continue;
                }
                com.fasterxml.jackson.databind.JsonNode n;
                try {
                    n = json.readTree(line);
                } catch (IOException e) {
                    continue;
                }
                com.fasterxml.jackson.databind.JsonNode u = n.path("message").path("usage");
                if ("assistant".equals(n.path("type").asText()) && u.isObject()) {
                    last = u.path("input_tokens").asLong() + u.path("cache_read_input_tokens").asLong()
                            + u.path("cache_creation_input_tokens").asLong();
                }
            }
        }
        return last;
    }

    public static Final findFinal(Path stdout, ObjectMapper json) throws IOException {
        return findFinal(stdout, json, -1);
    }

    /**
     * Like {@link #findFinal(Path, ObjectMapper)}, but the first answer written after
     * {@code skipReplyAfter} is left out (it answers a bridge message, not the task; it stays
     * in the transcript). Answers after that one are kept: the agent went on working.
     */
    public static Final findFinal(Path stdout, ObjectMapper json, long skipReplyAfter) throws IOException {
        List<String> results = new ArrayList<>();
        boolean[] error = {false};
        String[] session = {null};
        boolean[] skipped = {skipReplyAfter < 0};
        forEachLine(stdout, 0, true, (offset, line) -> {
            JsonNode n = parse(line, json);
            if (isFinal(n) && !skipped[0] && offset > skipReplyAfter) {
                skipped[0] = true;
                if (session[0] == null) {
                    session[0] = n.path("session_id").asText(null);
                }
            } else if (isFinal(n)) {
                results.add(n.path("result").asText(""));
                error[0] = n.path("is_error").asBoolean(false);
                session[0] = n.path("session_id").asText(null);
            }
        });
        if (results.isEmpty()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        String earlierSummary = null;
        for (int i = 0; i < results.size(); i++) {
            String r = withoutProgressLines(results.get(i));
            if (i < results.size() - 1) {
                Summary.Split split = Summary.split(r);
                r = split.body();
                earlierSummary = split.summary() != null ? split.summary() : earlierSummary;
            } else if (earlierSummary != null && Summary.split(r).summary() == null) {
                // a later turn (after a background command ended) without its own summary:
                // keep the one the agent gave for the task
                r = r.stripTrailing() + "\n\nSUMMARY: " + earlierSummary;
            }
            if (!r.isBlank() || i == results.size() - 1) {
                parts.add(r);
            }
        }
        return new Final(String.join("\n\n", parts), error[0], session[0]);
    }

    // "PLAN: ..." / "STEP 2: ..." lines the agent writes for the progress view, in the exact
    // form the bridge asks for; only at the start of an answer, where they are markers, not content
    private static final Pattern PROGRESS_MARKER = Pattern.compile("^[*_]*(?:PLAN|STEP\\s+\\d{1,3})[*_]*\\s*:.*$");

    /** The answer without the leading PLAN/STEP marker lines. */
    public static String withoutProgressLines(String text) {
        String[] lines = text.split("\n", -1);
        int i = 0;
        while (i < lines.length && (lines[i].isBlank() || PROGRESS_MARKER.matcher(lines[i].strip()).matches())) {
            i++;
        }
        return i == 0 ? text : String.join("\n", java.util.Arrays.copyOfRange(lines, i, lines.length));
    }

    /** True for a {@code result} event: the agent's answer at the end of a turn. */
    static boolean isFinal(JsonNode n) {
        return n != null && n.has("result") && "result".equals(n.path("type").asText(""));
    }

    /** Writes a readable transcript of the whole run, with added messages where they were delivered. */
    public static void writeTranscript(Path stdout, Path out, ObjectMapper json, List<Insert> inserts)
            throws IOException {
        Iterator<Insert> ins = sorted(inserts).iterator();
        Insert[] next = {ins.hasNext() ? ins.next() : null};
        try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
            IOException[] failed = {null};
            forEachLine(stdout, 0, true, (offset, line) -> {
                try {
                    while (next[0] != null && next[0].offset() <= offset) {
                        w.write("\n" + insertLine(next[0], true) + "\n");
                        next[0] = ins.hasNext() ? ins.next() : null;
                    }
                    for (String s : describe(parse(line, json), true)) {
                        w.write(s);
                        w.write("\n");
                    }
                } catch (IOException e) {
                    failed[0] = e;
                }
            });
            while (next[0] != null) {
                w.write("\n" + insertLine(next[0], true) + "\n");
                next[0] = ins.hasNext() ? ins.next() : null;
            }
            if (failed[0] != null) {
                throw failed[0];
            }
        }
    }

    public static void writeTranscript(Path stdout, Path out, ObjectMapper json) throws IOException {
        writeTranscript(stdout, out, json, List.of());
    }

    /** The last {@code max} steps of a stream that may still be growing. */
    public static List<String> recentSteps(Path stdout, int max, ObjectMapper json) throws IOException {
        return snapshot(stdout, max, json, List.of()).steps();
    }

    /** The last {@code max} steps (added messages included) and the cursor after the last complete line. */
    public static Snapshot snapshot(Path stdout, int max, ObjectMapper json, List<Insert> inserts)
            throws IOException {
        if (!Files.isRegularFile(stdout)) {
            return new Snapshot(List.of(), 0);
        }
        Deque<String> steps = new ArrayDeque<>();
        long len = Files.size(stdout);
        long start = Math.max(0, len - TAIL_BYTES);
        Iterator<Insert> ins = sorted(inserts).stream().filter(i -> i.offset() >= start).iterator();
        Insert[] next = {ins.hasNext() ? ins.next() : null};
        long cursor = forEachLine(stdout, start, (offset, line) -> {
            while (next[0] != null && next[0].offset() <= offset) {
                add(steps, insertLine(next[0], false), max);
                next[0] = ins.hasNext() ? ins.next() : null;
            }
            for (String s : describe(parse(line, json), false)) {
                add(steps, s, max);
            }
        });
        while (next[0] != null && next[0].offset() <= cursor) {
            add(steps, insertLine(next[0], false), max);
            next[0] = ins.hasNext() ? ins.next() : null;
        }
        return new Snapshot(new ArrayList<>(steps), Math.max(cursor, start));
    }

    /**
     * How many steps the agent made after {@code cursor}; {@code Integer.MAX_VALUE} if the
     * cursor is not a position in this stream or is very far behind.
     */
    public static int stepsSince(Path stdout, long cursor, ObjectMapper json) throws IOException {
        List<String> s = stepsAfter(stdout, cursor, json);
        return s == null ? Integer.MAX_VALUE : s.size();
    }

    /**
     * The steps the agent made after {@code cursor}, or null if the cursor is not a
     * position in this stream or is very far behind.
     */
    public static List<String> stepsAfter(Path stdout, long cursor, ObjectMapper json) throws IOException {
        if (!Files.isRegularFile(stdout)) {
            return cursor == 0 ? List.of() : null;
        }
        long len = Files.size(stdout);
        if (cursor < 0 || cursor > len || len - cursor > SINCE_MAX_BYTES) {
            return null;
        }
        List<String> out = new ArrayList<>();
        forEachLine(stdout, cursor, (offset, line) -> out.addAll(describe(parse(line, json), false)));
        return out;
    }

    private static void add(Deque<String> steps, String s, int max) {
        steps.addLast(s);
        if (steps.size() > max) {
            steps.removeFirst();
        }
    }

    private static List<Insert> sorted(List<Insert> inserts) {
        List<Insert> l = new ArrayList<>(inserts == null ? List.of() : inserts);
        l.sort(Comparator.comparingLong(Insert::offset));
        return l;
    }

    private static String insertLine(Insert i, boolean full) {
        String text = full ? i.text().strip() : cut(oneLine(i.text()), STEP_CHARS);
        return (i.fromBridge() ? "✉ The bridge asked the agent: " : "✉ Message from the caller (approved): ")
                + (full ? indent(text) : text);
    }

    /**
     * Calls {@code onLine(offset, line)} for every complete line starting at {@code from}
     * (or at the first line start after it, when {@code from} is inside a line).
     *
     * @return the offset just after the last complete line (the cursor)
     */
    static long forEachLine(Path file, long from, BiConsumer<Long, String> onLine) throws IOException {
        return forEachLine(file, from, false, onLine);
    }

    /** @param withTail also pass an unterminated last line (for a finished stream) */
    static long forEachLine(Path file, long from, boolean withTail, BiConsumer<Long, String> onLine)
            throws IOException {
        long pos = from;
        boolean skipFirst = false;
        if (from > 0) {
            try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
                f.seek(from - 1);
                skipFirst = f.read() != '\n';      // started mid-line: that partial line is dropped
            }
        }
        long lineStart = from;
        try (InputStream in = Files.newInputStream(file)) {
            in.skipNBytes(from);
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[64 * 1024];
            for (int r; (r = in.read(chunk)) > 0; ) {
                for (int i = 0; i < r; i++) {
                    pos++;
                    if (chunk[i] == '\n') {
                        if (skipFirst) {
                            skipFirst = false;
                        } else {
                            onLine.accept(lineStart, buf.toString(StandardCharsets.UTF_8));
                        }
                        buf.reset();
                        lineStart = pos;
                    } else {
                        buf.write(chunk[i]);
                    }
                }
            }
            if (withTail && buf.size() > 0 && !skipFirst) {
                onLine.accept(lineStart, buf.toString(StandardCharsets.UTF_8));
            }
        }
        return lineStart;
    }

    private static JsonNode parse(String line, ObjectMapper json) {
        String t = line.strip();
        if (t.isEmpty() || t.charAt(0) != '{') {
            return null;
        }
        try {
            return json.readTree(t);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * One event as readable lines.
     *
     * @param full true for the transcript (tool results included), false for progress steps
     */
    static List<String> describe(JsonNode n, boolean full) {
        List<String> out = new ArrayList<>();
        if (n == null) {
            return out;
        }
        switch (n.path("type").asText("")) {
            case "system" -> {
                switch (n.path("subtype").asText("")) {
                    case "init" -> {
                        if (full) {
                            out.add("[start] session " + n.path("session_id").asText("?")
                                    + (n.hasNonNull("model") ? ", model " + n.path("model").asText() : ""));
                        }
                    }
                    // Background commands (undocumented events of Claude Code's stream-json)
                    case "task_started" -> {
                        if (n.path("is_backgrounded").asBoolean(false)) {
                            out.add("⏳ Started in the background: "
                                    + cut(oneLine(n.path("description").asText("")), STEP_CHARS));
                        }
                    }
                    case "task_updated" -> {
                        if (n.path("patch").path("is_backgrounded").asBoolean(false)) {
                            out.add("⏳ Moved to the background (still running)");
                        }
                    }
                    case "task_notification" -> {
                        String summary = n.path("summary").asText("");
                        out.add("⏹ " + (summary.isBlank()
                                ? "Background task " + n.path("status").asText("ended")
                                : cut(oneLine(summary), STEP_CHARS)));
                    }
                    default -> { }
                }
            }
            case "assistant" -> {
                for (JsonNode c : content(n)) {
                    switch (c.path("type").asText("")) {
                        case "text" -> {
                            String text = c.path("text").asText("").strip();
                            if (!text.isEmpty()) {
                                out.add(full ? "\nClaude: " + text + "\n" : "Claude: " + cut(oneLine(text), STEP_CHARS));
                            }
                        }
                        case "tool_use" -> out.add("→ " + toolCall(c));
                        default -> { }
                    }
                }
            }
            case "user" -> {
                if (!full) {
                    break;
                }
                for (JsonNode c : content(n)) {
                    if ("tool_result".equals(c.path("type").asText())) {
                        String text = toolResultText(c.path("content"));
                        String head = c.path("is_error").asBoolean(false) ? "  ← error: " : "  ← ";
                        out.add(head + indent(cut(text.strip(), TOOL_RESULT_CHARS)));
                    }
                }
            }
            case "result" -> {
                String end = "[end] " + (n.path("is_error").asBoolean(false) ? "error" : "done")
                        + (n.has("num_turns") ? ", turns " + n.path("num_turns").asInt() : "")
                        + (n.has("duration_ms") ? ", " + n.path("duration_ms").asLong() / 1000 + " s" : "")
                        + (n.has("total_cost_usd")
                                ? String.format(java.util.Locale.ROOT, ", $%.4f", n.path("total_cost_usd").asDouble())
                                : "");
                out.add(full ? "\n" + end : end);
            }
            default -> { }
        }
        return out;
    }

    private static Iterable<JsonNode> content(JsonNode n) {
        JsonNode c = n.path("message").path("content");
        return c.isArray() ? c : List.of();
    }

    /** "Read(src/App.java)", "Bash(mvn test)", otherwise the tool name and its compact input. */
    static String toolCall(JsonNode c) {
        String name = c.path("name").asText("?");
        JsonNode in = c.path("input");
        String arg = null;
        for (String key : List.of("command", "file_path", "path", "pattern", "url", "query", "description")) {
            if (in.hasNonNull(key)) {
                arg = in.path(key).asText();
                break;
            }
        }
        if (arg == null) {
            arg = in.isMissingNode() || in.isEmpty() ? "" : in.toString();
        }
        return name + "(" + cut(oneLine(arg), STEP_CHARS) + ")";
    }

    private static String toolResultText(JsonNode content) {
        if (content.isTextual()) {
            return content.asText();
        }
        StringBuilder sb = new StringBuilder();
        if (content.isArray()) {
            Iterator<JsonNode> it = content.elements();
            while (it.hasNext()) {
                JsonNode p = it.next();
                if ("text".equals(p.path("type").asText())) {
                    sb.append(p.path("text").asText()).append('\n');
                } else {
                    sb.append('[').append(p.path("type").asText("?")).append("]\n");
                }
            }
        }
        return sb.toString();
    }

    private static String oneLine(String s) {
        return s.replaceAll("\\s+", " ").strip();
    }

    private static String indent(String s) {
        return s.replace("\n", "\n    ");
    }

    static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
