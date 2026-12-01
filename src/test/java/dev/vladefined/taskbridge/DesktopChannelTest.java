package dev.vladefined.taskbridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import dev.vladefined.taskbridge.core.RunMode;
import dev.vladefined.taskbridge.core.Task;
import dev.vladefined.taskbridge.core.TaskStatus;
import dev.vladefined.taskbridge.core.UiText;
import dev.vladefined.taskbridge.desktop.ToastXml;

class DesktopChannelTest {

    static final UiText EN = UiText.of("en");
    static final UiText RU = UiText.of("ru");

    static Task task(String text) {
        return new Task("abc", "pibench", RunMode.CONTINUE, null, text, "cloud <thread>", "a".repeat(64),
                TaskStatus.PENDING, null, Instant.now(), null, null, "tok", null, null, null, false, null, null, null, null, null);
    }

    static Task withContext(Long tokens) {
        return new Task("abc", "pibench", RunMode.CONTINUE, null, "do it", "s", "a".repeat(64),
                TaskStatus.PENDING, null, Instant.now(), null, null, "tok", null, null, null, false, null, null, null,
                tokens, null);
    }

    @Test
    void largeContinuedContextIsTheToastsFirstLine() {
        String xml = ToastXml.build(RU, withContext(183_400L), "http://x/t/tok", true, 1200);
        assertThat(xml.indexOf("<text>⚠️ Большой контекст: ≈183k")).isPositive()
                .isLessThan(xml.indexOf("Задача abc"));
        assertThat(ToastXml.build(RU, withContext(20_000L), "http://x/t/tok", true, 1200)).doesNotContain("⚠️");
        assertThat(ToastXml.build(RU, withContext(null), "http://x/t/tok", true, 1200)).doesNotContain("⚠️");
    }

    @Test
    void telegramRequestShowsTheContextAndWarnsFirst() {
        String big = dev.vladefined.taskbridge.telegram.TelegramFormat.request(EN, withContext(183_400L));
        assertThat(big).startsWith("⚠️ Large context: ≈183k tokens").contains("Context of the continued session: ≈183k tokens");
        String small = dev.vladefined.taskbridge.telegram.TelegramFormat.request(EN, withContext(20_000L));
        assertThat(small).startsWith("Task abc").contains("≈20k tokens");
        assertThat(dev.vladefined.taskbridge.telegram.TelegramFormat.request(EN, withContext(null)))
                .doesNotContain("Context");
    }

    @Test
    void toastEscapesTaskText() {
        String xml = ToastXml.build(EN, task("</text><action content=\"x\" arguments=\"evil\"/>"),
                "http://127.0.0.1:8766/t/tok", false, 300);
        assertThat(xml).doesNotContain("arguments=\"evil\"").contains("&lt;/text&gt;");
        assertThat(xml).contains("http://127.0.0.1:8766/t/tok/approve");
    }

    @Test
    void requestedEffortIsShownOnApproval() {
        Task c = withContext(null);
        Task t = new Task(c.id(), c.folder(), c.mode(), null, c.text(), c.sender(), c.sha256(), c.status(), null,
                c.createdAt(), null, null, "tok", null, null, null, false, null, null, null, null, "max");
        assertThat(dev.vladefined.taskbridge.telegram.TelegramFormat.request(RU, t)).contains("Effort: max");
        assertThat(ToastXml.build(RU, t, "http://x", true, 1200, false)).contains("effort max");
        assertThat(dev.vladefined.taskbridge.telegram.TelegramFormat.request(RU, c)).doesNotContain("Effort");
    }

    @Test
    void truncatedResultMessageFitsTelegramAndSaysSo() {
        Task t = new Task("abc", "pibench", RunMode.CONTINUE, null, "x", "s", "a".repeat(64),
                TaskStatus.DONE, "telegram", Instant.now(), null, 1L, "tok", "y".repeat(3500), "sess",
                Instant.now(), true, "/out/abc.txt", null, null, null, null);
        String msg = dev.vladefined.taskbridge.telegram.TelegramFormat.result(EN, t);
        assertThat(msg.length()).isLessThanOrEqualTo(4096);
        assertThat(msg).contains("the full output is attached");
        String ru = dev.vladefined.taskbridge.telegram.TelegramFormat.result(RU, t);
        assertThat(ru.length()).isLessThanOrEqualTo(4096);
        assertThat(ru).contains("полный вывод во вложении");
    }

    @Test
    void protocolButtonsDecideWithoutTheBrowser() {
        String xml = ToastXml.build(EN, task("hi"), "http://127.0.0.1:8766/t/tok", true, 300);
        assertThat(xml).contains("arguments=\"claude-bridge:approve/tok\"")
                .contains("arguments=\"claude-bridge:reject/tok\"")
                .doesNotContain("/t/tok/approve");
    }

    @Test
    void resultToastShowsTheSummaryEscaped() {
        Task t = new Task("abc", "pibench", RunMode.NEW, null, "x", "s", "a".repeat(64),
                TaskStatus.DONE, "desktop", Instant.now(), null, null, "tok", "long answer", "sess",
                Instant.now(), false, null, "Fixed <b>2</b> tests", null, null, null);
        assertThat(ToastXml.finished(RU, t)).contains("Готово: abc").contains("Fixed &lt;b&gt;2&lt;/b&gt; tests")
                .doesNotContain("long answer").doesNotContain("launch=");
    }

    @Test
    void handlerScriptOnlyAcceptsOurShape() {
        String ps = dev.vladefined.taskbridge.desktop.ProtocolHandlerAccess.script(8766);
        assertThat(ps).contains("-cnotmatch '^claude-bridge:/*(approve|reject)/([A-Za-z0-9_-]{43})/?$'")
                .contains("http://127.0.0.1:8766/t/");
    }

    @Test
    void longTextCannotBeApprovedFromTheToast() {
        String xml = ToastXml.build(EN, task("x".repeat(500)), "http://127.0.0.1:8766/t/tok", false, 300);
        assertThat(xml).doesNotContain("/approve").contains("Open in full").contains("/reject");
    }

    @Test
    void longerTextIsShownWholeInBlocksAndCanBeApproved() {
        String text = ("word ".repeat(100) + "\n").repeat(2).strip() + " END";
        String xml = ToastXml.build(EN, task(text), "http://127.0.0.1:8766/t/tok", true, 1200);
        assertThat(xml).contains("claude-bridge:approve/tok").contains("<group><subgroup>")
                .contains("Full text (" + text.length() + " characters)").contains("END");
        String joined = String.join(" ", ToastXml.blocks(text, 300));
        assertThat(joined.replaceAll("\\s+", " ")).isEqualTo(text.replaceAll("\\s+", " "));
        assertThat(ToastXml.blocks(text, 300)).allSatisfy(b -> assertThat(b.length()).isLessThanOrEqualTo(300));
    }

    @Test
    void shortTextKeepsThePlainLayout() {
        assertThat(ToastXml.build(EN, task("hi"), "http://127.0.0.1:8766/t/tok", true, 1200)).doesNotContain("<group>");
    }

    @Test
    void approveTruncatedKeepsTheButtonAndSaysWhatIsCut() {
        String xml = ToastXml.build(EN, task("y".repeat(2000)), "http://127.0.0.1:8766/t/tok", true, 1200, true);
        assertThat(xml).contains("claude-bridge:approve/tok").contains("First 1200 of 2000 characters")
                .doesNotContain("Open in full");
    }

    @Test
    void manyShortLinesCountByHeightNotByCharacters() {
        String lines = "ok\n".repeat(40).strip();      // 119 characters, but 40 lines
        String xml = ToastXml.build(EN, task(lines), "http://127.0.0.1:8766/t/tok", true, 1200);
        assertThat(xml).doesNotContain("claude-bridge:approve/tok").contains("Open in full");
        String forced = ToastXml.build(EN, task(lines), "http://127.0.0.1:8766/t/tok", true, 1200, true);
        assertThat(forced).contains("claude-bridge:approve/tok").contains("of 119 characters, the rest is not shown");
    }
}
