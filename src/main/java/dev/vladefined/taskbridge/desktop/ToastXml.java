package dev.vladefined.taskbridge.desktop;

import java.nio.file.Files;
import java.nio.file.Path;

import dev.vladefined.taskbridge.access.AccessPolicy;
import dev.vladefined.taskbridge.access.FolderRequest;
import dev.vladefined.taskbridge.core.Task;
import dev.vladefined.taskbridge.core.TaskMessage;
import dev.vladefined.taskbridge.core.UiText;

/** Builds the Windows toast XML. Every piece of task data is XML-escaped. */
public final class ToastXml {

    /** Scheme of the background handler registered by {@link ProtocolHandler}. */
    public static final String SCHEME = "claude-bridge";
    static final int RESULT_PREVIEW_CHARS = 200;

    private ToastXml() {
    }

    /**
     * The approval toast.
     *
     * @param pageUrl local page, e.g. http://127.0.0.1:8766/t/TOKEN (clicking the toast body opens it)
     * @param protocolButtons true: buttons call {@code claude-bridge:approve/TOKEN}, handled in the
     *                        background with no browser; false: buttons open the local page
     * @param previewChars if the text is longer, "Approve" is replaced by "Open": you only
     *                     approve from the toast what the toast can show in full (see {@link #body}).
     */
    public static String build(UiText ui, Task t, String pageUrl, boolean protocolButtons, int previewChars) {
        return build(ui, t, pageUrl, protocolButtons, previewChars, false);
    }

    /**
     * @param approveTruncated true: "Approve" stays in the toast even when the text is longer than
     *                         {@code previewChars}; the toast says how much of it is not shown
     */
    public static String build(UiText ui, Task t, String pageUrl, boolean protocolButtons, int previewChars,
                               boolean approveTruncated) {
        boolean fits = approveTruncated || fitsWhole(t.text(), previewChars);
        String approve = fits
                ? action(ui.t("toast.approve"), decision(t, pageUrl, protocolButtons, "approve"))
                : action(ui.t("toast.open"), pageUrl);
        return "<toast scenario=\"reminder\" activationType=\"protocol\" launch=\"" + esc(pageUrl) + "\">"
                + "<visual><binding template=\"ToastGeneric\">"
                + (t.largeContext() ? "<text>" + esc(ui.t("task.context.large", Task.tokens(t.contextTokens())))
                        + "</text>" : "")
                + "<text>" + esc(ui.t("task.title", t.id()) + " → " + t.folder()) + "</text>"
                + body(ui, t.text(), previewChars)
                + "<text placement=\"attribution\">" + esc((t.extraToolList().isEmpty() ? ""
                        : "⚠️ +" + String.join(", ", t.extraToolList()) + " · ")
                        + (t.effort() == null ? "" : "effort " + t.effort() + " · ")
                        + ui.t("toast.from", t.sender()) + " · " + t.shortHash()) + "</text>"
                + "</binding></visual>"
                + "<actions>" + approve
                + action(ui.t("toast.reject"), decision(t, pageUrl, protocolButtons, "reject")) + "</actions>"
                + "<audio src=\"ms-winsoundevent:Notification.Reminder\"/>"
                + "</toast>";
    }

    /** Approval toast for a message to a running task. Long text: "Open" instead of "Send", as for tasks. */
    public static String message(UiText ui, Task t, TaskMessage m, String pageUrl, boolean protocolButtons,
                                 int previewChars) {
        return message(ui, t, m, pageUrl, protocolButtons, previewChars, false);
    }

    public static String message(UiText ui, Task t, TaskMessage m, String pageUrl, boolean protocolButtons,
                                 int previewChars, boolean approveTruncated) {
        boolean fits = approveTruncated || fitsWhole(m.text(), previewChars);
        String send = fits
                ? action(ui.t("toast.send"), decision(m.desktopToken(), pageUrl, protocolButtons, "approve"))
                : action(ui.t("toast.open"), pageUrl);
        return "<toast scenario=\"reminder\" activationType=\"protocol\" launch=\"" + esc(pageUrl) + "\">"
                + "<visual><binding template=\"ToastGeneric\">"
                + "<text>" + esc(ui.t("toast.msg.title", t.id()) + " → " + t.folder()) + "</text>"
                + body(ui, m.text(), previewChars)
                + "<text placement=\"attribution\">" + esc(ui.t("toast.from", m.sender()) + " · " + m.shortHash()) + "</text>"
                + "</binding></visual>"
                + "<actions>" + send
                + action(ui.t("toast.reject"), decision(m.desktopToken(), pageUrl, protocolButtons, "reject")) + "</actions>"
                + "<audio src=\"ms-winsoundevent:Notification.Reminder\"/>"
                + "</toast>";
    }

    /** Approval toast for a folder request: path and tool changes; the reason is on the page. */
    public static String folder(UiText ui, FolderRequest r, String pageUrl, boolean protocolButtons) {
        StringBuilder text = new StringBuilder(r.path());
        if (!r.addTools().isEmpty()) {
            text.append("\n+ ").append(AccessPolicy.describe(r.addTools()));
        }
        if (!r.removeTools().isEmpty()) {
            text.append("\n− ").append(String.join(", ", r.removeTools()));
        }
        String body = text.length() > 300 ? text.substring(0, 300) + "…" : text.toString();
        return "<toast scenario=\"reminder\" activationType=\"protocol\" launch=\"" + esc(pageUrl) + "\">"
                + "<visual><binding template=\"ToastGeneric\">"
                + "<text>" + esc(ui.t("toast.folder.title", r.kind().name().toLowerCase(java.util.Locale.ROOT), r.name())) + "</text>"
                + "<text>" + esc(body) + "</text>"
                + "<text placement=\"attribution\">" + esc(ui.t("toast.from", r.sender())) + "</text>"
                + "</binding></visual>"
                + "<actions>" + action(ui.t("toast.allow"), decision(r.desktopToken(), pageUrl, protocolButtons, "approve"))
                + action(ui.t("toast.reject"), decision(r.desktopToken(), pageUrl, protocolButtons, "reject")) + "</actions>"
                + "<audio src=\"ms-winsoundevent:Notification.Reminder\"/>"
                + "</toast>";
    }

    /** The toast after a run: the agent's summary (or the start of its answer). Click opens the full output. */
    public static String finished(UiText ui, Task t) {
        String title = ui.t(t.status() == dev.vladefined.taskbridge.core.TaskStatus.DONE ? "result.done" : "result.failed",
                t.id()) + " → " + t.folder();
        String text;
        if (t.summary() != null) {
            text = t.summary();
        } else {
            String r = t.result() == null || t.result().isBlank() ? ui.t("result.empty") : t.result().strip();
            text = r.length() > RESULT_PREVIEW_CHARS ? r.substring(0, RESULT_PREVIEW_CHARS) + "…" : r;
        }
        String launch = "";
        if (t.outputPath() != null && Files.isRegularFile(Path.of(t.outputPath()))) {
            launch = " activationType=\"protocol\" launch=\""
                    + esc(Path.of(t.outputPath()).toUri().toString()) + "\"";
        }
        return "<toast" + launch + ">"
                + "<visual><binding template=\"ToastGeneric\">"
                + "<text>" + esc(title) + "</text>"
                + "<text>" + esc(text) + "</text>"
                + (launch.isEmpty() ? "" : "<text placement=\"attribution\">" + esc(ui.t("toast.open-output")) + "</text>")
                + "</binding></visual>"
                + "</toast>";
    }

    /** Up to this length the text goes in the toast's own text line, as it always did. */
    static final int PLAIN_CHARS = 200;
    /** One adaptive block of a long text; a block of this size showed in full on Windows (01.12.2026). */
    static final int BLOCK_CHARS = 300;

    /**
     * The text to approve. A toast's own text lines show only about 4 lines, so a longer text
     * goes into adaptive {@code <group>} blocks, which show it whole (checked live on Windows).
     * Longer than {@code previewChars}: only the first {@code previewChars} characters, with a line
     * saying so; the caller then offers "Open" instead of "Approve" unless told otherwise.
     */
    static String body(UiText ui, String text, int previewChars) {
        if (shownLength(text) <= PLAIN_CHARS) {      // at most 3 lines: the toast's own line shows them
            return "<text>" + esc(text) + "</text>";
        }
        boolean cut = !fitsWhole(text, previewChars);
        String head = cut ? prefix(text, previewChars) : text;
        String shown = cut ? head + "…" : text;
        StringBuilder sb = new StringBuilder("<text>" + esc(cut
                ? ui.t("toast.text-cut", head.length(), text.length())
                : ui.t("toast.text-below", text.length())) + "</text>");
        for (String block : blocks(shown, BLOCK_CHARS)) {
            sb.append("<group><subgroup><text hint-style=\"body\" hint-wrap=\"true\">")
                    .append(esc(block)).append("</text></subgroup></group>");
        }
        return sb.toString();
    }

    /**
     * A toast has a height limit: text below it is cut off, and the buttons with it (seen live:
     * ~1800 characters of prose hid the buttons, ~1100 did not). Height depends on lines, not
     * characters, so a short line counts as a full one ({@link #LINE_CHARS}).
     */
    static final int LINE_CHARS = 60;

    static boolean fitsWhole(String text, int budget) {
        return shownLength(text) <= budget;
    }

    /** Characters plus the empty part of every short line: roughly what the text costs in height. */
    static int shownLength(String text) {
        int n = 0;
        for (String line : text.strip().split("\\R", -1)) {
            n += Math.max(line.length(), LINE_CHARS);
        }
        return n;
    }

    /** The longest start of the text whose {@link #shownLength} fits the budget. */
    static String prefix(String text, int budget) {
        StringBuilder out = new StringBuilder();
        int used = 0;
        for (String line : text.strip().split("\\R", -1)) {
            int cost = Math.max(line.length(), LINE_CHARS);
            if (used + cost > budget) {
                int room = budget - used;
                if (room > LINE_CHARS / 2) {
                    out.append(line, 0, Math.min(line.length(), room));
                }
                break;
            }
            out.append(line).append('\n');
            used += cost;
        }
        return out.toString().strip();
    }

    /** Splits text into pieces of at most {@code max} chars, at a line break or a space where possible. */
    public static java.util.List<String> blocks(String text, int max) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String rest = text.strip();
        while (rest.length() > max) {
            int cut = rest.lastIndexOf('\n', max);
            if (cut < max / 2) {
                cut = rest.lastIndexOf(' ', max);
            }
            if (cut < max / 2) {
                cut = max;
            }
            out.add(rest.substring(0, cut).strip());
            rest = rest.substring(cut).strip();
        }
        if (!rest.isEmpty()) {
            out.add(rest);
        }
        return out;
    }

    private static String decision(Task t, String pageUrl, boolean protocolButtons, String what) {
        return decision(t.desktopToken(), pageUrl, protocolButtons, what);
    }

    private static String decision(String token, String pageUrl, boolean protocolButtons, String what) {
        return protocolButtons ? SCHEME + ":" + what + "/" + token : pageUrl + "/" + what;
    }

    private static String action(String label, String url) {
        return "<action content=\"" + esc(label) + "\" activationType=\"protocol\" arguments=\"" + esc(url) + "\"/>";
    }

    static String esc(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&apos;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
