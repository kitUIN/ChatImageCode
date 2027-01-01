package io.github.kituin.ChatImageCode;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

class DraftTest {
    private final String png = ImageAccess.fileUri(Paths.get("private folder", "image,1.png"));
    private final String gif = ImageAccess.fileUri(Paths.get("private folder", "loop.gif"));
    private final String a = "ci://00112233445546778899aabbccddeeff.png";
    private final String b = "ci://11223344556647889900aabbccddeeff.gif";
    private Object connection = new Object();
    private final List<Path> sources = new ArrayList<>();
    private final List<CompletableFuture<Receipt>> uploads = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();
    private final List<ChatImageFrame.FrameError> failed = new ArrayList<>();
    private final Queue<Runnable> game = new ArrayDeque<>();

    private final ImageAccess.Draft draft = new ImageAccess.Draft(() -> connection, (session, path) -> {
        assertSame(connection, session);
        sources.add(path);
        uploads.add(new CompletableFuture<>());
        return uploads.get(uploads.size() - 1);
    }, failed::add);

    private static final class Receipt implements ImageAccess.Stored {
        private final String ref;
        private boolean valid = true;
        private boolean reusable = true;

        Receipt(String ref) {
            this.ref = ref;
        }

        @Override public String ref() { return ref; }
        @Override public boolean valid() { return valid; }
        @Override public boolean reusable() { return valid && reusable; }
    }

    private boolean submit(String message) {
        return draft.intercept(message, true, game::add, ready -> {
            // A loader may pass an equal copy through the vanilla chat hook.
            if (!draft.intercept(new String(ready), true, game::add, sent::add)) sent.add(ready);
        });
    }

    private void flush() {
        while (!game.isEmpty()) game.remove().run();
    }

    @Test void onlyExplicitFileSubmissionsMayUpload() {
        assertFalse(submit("hello"));
        assertFalse(submit("profile://user"));
        assertFalse(submit("/chatimage url https://example.com/logo.png"));
        assertFalse(submit("[[CICode,url=" + a + "]]"));
        assertTrue(draft.intercept(png, false, game::add, sent::add));
        assertTrue(uploads.isEmpty());
        connection = null;
        assertTrue(submit(png));
        assertTrue(uploads.isEmpty());
        assertEquals(Collections.singletonList(ChatImageFrame.FrameError.NO_ATTACHMENT_CHANNEL), failed);
        assertTrue(sent.isEmpty());
    }

    @Test void selectionsStayPrivateAndOnlyResolveOnExplicitSubmission() {
        Path source = Paths.get(String.join("", Collections.nCopies(45, "private")), "a.png'b,$.png");
        String code = "[[CICode,url=" + ImageAccess.fileUri(source) + "]][[CICode,url=" + gif + "]]";
        String field = draft.select(code, "", "");
        assertTrue(field.matches("\\[\\[CICode,url=ci-draft://[0-9a-f]{26}\\.png\\]\\]"
                + "\\[\\[CICode,url=ci-draft://[0-9a-f]{26}\\.gif\\]\\]"));
        assertTrue(ImageAccess.containsLocalUri(field));
        assertTrue(draft.intercept(field, false, game::add, sent::add));
        assertTrue(uploads.isEmpty());
        assertTrue(submit("before " + field + " after"));
        assertEquals(2, uploads.size());
        assertEquals(source.toAbsolutePath().normalize(), sources.get(0));
        uploads.get(1).complete(new Receipt(b));
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList("before [[CICode,url=" + a + "]][[CICode,url=" + b + "]] after"), sent);
    }

    @Test void namedFilesRoundTripInOrderWithoutExposingTheirDirectories() {
        String name = "海边.日落+, &#44;]]";
        Path source = Paths.get("private folder", name + ".PNG");
        String code = "[[CICode,url=" + ImageAccess.fileUri(source) + "]][[CICode,url=" + gif + "]]";
        String field = draft.select(code, "左右", "", 1, true);
        assertFalse(field.contains("private"));
        assertFalse(field.contains("file:"));
        assertTrue(field.contains("name=海边.日落+&#44; &#38;#44;&#93;&#93;"));
        assertTrue(field.contains("name=loop,"));
        assertTrue(submit("左" + field + "右"));
        assertEquals(source.toAbsolutePath(), sources.get(0));
        uploads.get(1).complete(new Receipt(b));
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList("左" + ImageAccess.imageCommand(a, name)
                + ImageAccess.imageCommand(b, "loop") + "右"), sent);
        List<ImageMatch> matches = MessageParser.scan(sent.get(0), new ParseOptions(false, false));
        assertEquals(name, matches.get(0).getDescriptor().getName());
        assertEquals("loop", matches.get(1).getDescriptor().getName());
    }

    @Test void namesAreOptInAndCanBeEditedBeforeSubmission() {
        String code = "[[CICode,url=" + gif + "]]";
        assertFalse(draft.select(code, "", "", 0, false).contains("name="));
        assertTrue(draft.select(gif, "", "", 0, true).startsWith("ci-draft://"));
        String field = draft.select(code, "", "", 0, true);
        assertTrue(submit(field.replace("name=loop,", "name=手动,")));
        uploads.get(0).complete(new Receipt(b));
        flush();
        assertEquals(Collections.singletonList(ImageAccess.imageCommand(b, "手动")), sent);
        String command = "/chatimage send Manual ";
        String token = draft.select(code, command, "", command.length(), true);
        assertTrue(submit(command + token));
        uploads.get(1).complete(new Receipt(b));
        flush();
        assertEquals(command + b, sent.get(1));
    }

    @Test void onlyAutomaticNamesAreDroppedIfTheEscapedBatchWouldOverflow() {
        String code = "[[CICode,url=" + png + "]][[CICode,url=" + gif + "]]";
        String named = ImageAccess.imageCommand(a, "image,1") + ImageAccess.imageCommand(b, "loop");
        String prefix = String.join("", Collections.nCopies(256 - named.length(), "x"));
        String exact = draft.select(code, prefix, "", prefix.length(), true);
        assertEquals(256, prefix.length() + exact.length());
        assertTrue(exact.contains("name=image&#44;1"));
        String selected = "replace";
        String fallback = draft.select(code, prefix + selected + "尾", selected, prefix.length(), true);
        assertFalse(fallback.contains("name="));
        assertTrue(submit(prefix + fallback + "尾"));
        uploads.get(0).complete(new Receipt(a));
        uploads.get(1).complete(new Receipt(b));
        flush();
        assertEquals(Collections.singletonList(prefix + ImageAccess.imageCommand(a, null)
                + ImageAccess.imageCommand(b, null) + "尾"), sent);
        assertTrue(failed.isEmpty());
    }

    @Test void lateChannelRegistrationPreservesOnlySelectionsFromTheSamePlayConnection() {
        Object[] play = {new Object()};
        connection = null;
        ImageAccess.Draft early = new ImageAccess.Draft(() -> play[0], () -> connection, (session, path) -> {
            assertSame(connection, session);
            sources.add(path);
            return CompletableFuture.completedFuture(new Receipt(a));
        }, failed::add);
        String token = early.select(png, "", "", 0);
        assertTrue(early.intercept(token, true, game::add, sent::add));
        assertEquals(Collections.singletonList(ChatImageFrame.FrameError.NO_ATTACHMENT_CHANNEL), failed);
        assertTrue(sources.isEmpty());
        connection = new Object();
        assertTrue(early.intercept(token, true, game::add, sent::add));
        flush();
        assertEquals(Collections.singletonList(a), sent);
        assertEquals(1, sources.size());

        String second = early.select(gif, "", "", 0);
        assertTrue(early.intercept(second, true, game::add, sent::add));
        play[0] = new Object();
        flush();
        assertEquals(Collections.singletonList(a), sent);
        assertTrue(early.intercept(second, true, game::add, sent::add));
        assertEquals(2, sources.size());
        assertEquals(ChatImageFrame.FrameError.INVALID_URL, failed.get(1));
    }

    @Test void bareSelectionsUseTheLeftEdgeAndSurroundingTextForSeparators() {
        String insertion = draft.select(png + " " + gif, "左选中右", "选中", 1);
        assertTrue(submit("左" + insertion + "右"));
        uploads.get(0).complete(new Receipt(a));
        uploads.get(1).complete(new Receipt(b));
        flush();
        assertEquals(Collections.singletonList("左 " + a + " " + b + " 右"), sent);
        assertEquals(a.length(), draft.select(png, "左  右", "", 2).length());
        assertEquals(a.length() + 1, draft.select(png, "after", "", 0).length());
        assertEquals(a.length() + 1, draft.select(png, "before", "", 6).length());
        String code = "[[CICode,url=" + png + "]]";
        assertTrue(draft.select(code, "ab", "", 1).startsWith("[[CICode,"));
        assertTrue(draft.select(code, "ab", "", 1).endsWith("]]"));
        String command = "/chatimage url ";
        assertEquals(a.length(), draft.select(code, command + "x", "", command.length()).length());
    }

    @Test void addedSeparatorsCountTowardTheAtomicPasteLimit() {
        String prefix = String.join("", Collections.nCopies(256 - a.length() - 3, "a"));
        String selected = "replace";
        String exact = draft.select(png, prefix + selected + "b", selected, prefix.length());
        assertEquals(256, prefix.length() + exact.length() + 1);
        assertEquals(selected, draft.select(png, prefix + selected + "bc", selected, prefix.length()));
        assertEquals(Collections.singletonList(ChatImageFrame.FrameError.DRAFT_TOO_LONG), failed);
        assertTrue(submit(prefix + exact + "b"));
        assertEquals(1, uploads.size());
    }

    @Test void commandInsertionSeparatesTheUrlAndAccountsForTheLimit() {
        String command = "/chatimage url";
        String code = "[[CICode,url=" + png + "]]";
        String insertion = draft.select(code, command, "", command.length());
        assertTrue(insertion.startsWith(" ci-draft://"));
        assertTrue(submit(command + insertion));
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(command + " " + a), sent);

        String previous = "https://example.org/old.png";
        String prefix = "/chatimage send \"Wall map\" ";
        String replacement = draft.select(png, prefix + previous, previous, prefix.length());
        assertTrue(replacement.startsWith("ci-draft://"));
        assertEquals(a.length(), replacement.length());
        String full = "/chatimage send " + String.join("", Collections.nCopies(256 - a.length()
                - "/chatimage send ".length(), "a"));
        assertEquals("", draft.select(png, full, "", full.length()));
        assertEquals(Collections.singletonList(ChatImageFrame.FrameError.DRAFT_TOO_LONG), failed);
    }

    @Test void commandValidationKeepsInvalidUrlsInTheEditableDraft() {
        assertTrue(submit("/chatimage url oops"));
        assertTrue(submit("/chatimage send \"A sample\" ftp://example.org/image.png"));
        assertTrue(draft.intercept("/chatimage url oops", false, game::add, sent::add));
        assertEquals(Collections.nCopies(2, ChatImageFrame.FrameError.INVALID_URL), failed);
        assertTrue(sent.isEmpty());
        assertTrue(uploads.isEmpty());
        assertFalse(submit("/chatimage help"));
        assertFalse(submit("/chatimage url " + a));
    }

    @Test void placeholdersCannotBeForgedReopenedOrCarriedToAnotherServer() {
        String token = draft.select(png, "", "");
        assertEquals(a.length(), token.length());
        assertTrue(submit(token.replace(".png", ".gif")));
        assertTrue(submit(token + ".jpg"));
        assertTrue(submit(token.substring(0, token.length() - 2)));
        assertTrue(submit(png + " ci-draft://00000000000000000000000000.gif"));
        connection = new Object();
        assertTrue(submit(token));
        String later = draft.select(gif, "", "");
        draft.discard();
        assertTrue(submit(later));
        assertEquals(6, failed.size());
        assertTrue(uploads.isEmpty());
        assertTrue(sent.isEmpty());
    }

    @Test void pasteAndDropNeverInsertAPartialBatchOrDeleteASelection() {
        String prefix = String.join("", Collections.nCopies(256 - a.length(), "x"));
        String highlighted = "selected";
        String field = prefix + highlighted;
        assertEquals(highlighted, draft.select(png + " " + gif, field, highlighted));
        assertEquals(Collections.singletonList(ChatImageFrame.FrameError.DRAFT_TOO_LONG), failed);
        assertEquals(a.length(), draft.select(png, field, highlighted).length());
        assertEquals(highlighted, draft.select(png + " partial", field, highlighted));
        assertTrue(uploads.isEmpty());
    }

    @Test void commandReceivesABareSelectionAndRetryKeepsTheMapping() {
        String prefix = "/chatimage send \"Wall / map\" ";
        String token = draft.select("[[CICode,url=" + png + "]]", prefix, "");
        assertTrue(token.startsWith("ci-draft://"));
        assertTrue(submit(prefix + token));
        assertTrue(draft.cancelPending());
        assertTrue(submit(prefix + token));
        uploads.get(1).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(prefix + a), sent);
        assertFalse(ImageAccess.containsLocalUri(prefix + "https://example.org/a.png"));
        assertTrue(ImageAccess.containsLocalUri("chatimage url C:\\secret\\file.png"));
        assertTrue(ImageAccess.containsLocalUri("/chatimage send 名称 /private/image.png"));
    }

    @Test void selectingWhileUploadingDoesNotChangeTheOriginalBatch() {
        String first = draft.select(png, "", "");
        assertTrue(submit(first));
        String next = draft.select(gif, "", "");
        assertEquals(first, draft.selectedToken(png));
        assertEquals(next, draft.selectedToken(gif));
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(a), sent);
        assertTrue(submit(next));
        uploads.get(1).complete(new Receipt(b));
        flush();
        assertEquals(b, sent.get(1));
        draft.select(gif, "", "");
        assertNull(draft.selectedToken(png));
    }

    @Test void selectionDuringEncodingProtectsTheSubmittedTokenUntilUploadBegins() {
        String first = draft.select(png, "", "");
        String next = draft.select(gif, first, first, 0, false, first);
        assertEquals(first, draft.selectedToken(png));
        assertEquals(next, draft.selectedToken(gif));
        assertTrue(submit(first));
        assertEquals(Paths.get(java.net.URI.create(png)), sources.get(0));
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(a), sent);
        assertTrue(submit(next));
        uploads.get(1).complete(new Receipt(b));
        flush();
        assertEquals(b, sent.get(1));
    }

    @Test void validatesEntireDraftBeforeAnyUpload() {
        assertTrue(submit(png + " file:///truncated"));
        assertTrue(submit(png + " file:///wrong%xx.png"));
        assertTrue(submit("file:///invalid " + gif));
        assertTrue(submit("[[CICode,url=" + gif + ",name=truncated"));
        assertTrue(submit("[[CICode,url=" + png + ",url=" + gif + "]]"));
        assertTrue(submit("[[CICode,url=https://example.org/a.png,name=" + png + "]]"));
        assertTrue(submit("hello" + png));
        assertTrue(submit("https://example.org/a.png?url=" + png));
        assertTrue(submit("/say " + png));
        assertTrue(submit("/chatimage send " + png));
        assertTrue(submit(String.join("", Collections.nCopies(216, "x")) + " " + png));
        assertTrue(uploads.isEmpty());
        assertEquals(11, failed.size());
        assertTrue(sent.isEmpty());
        String prefix = String.join("", Collections.nCopies(255 - a.length(), "x")) + " ";
        assertTrue(submit(prefix + png));
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(prefix + a), sent);
    }

    @Test void aFileInMetadataOrAQuotedQueryIsNotAnAttachmentSelection() {
        assertTrue(submit("[[CICode,name=" + png + ",url=" + png + "]]"));
        assertTrue(submit("/chatimage send \"" + png + "\" " + a));
        assertTrue(submit("https://example.org/a.png?url=\"" + png + "\""));
        assertTrue(submit("https://example.org/a.png?url='" + png + "'"));
        assertTrue(uploads.isEmpty());
        assertEquals(4, failed.size());
    }

    @Test void waitsForEveryReceiptAndReplaysOnceOnGameThreadInOriginalOrder() {
        String text = "before [[CICode,nsfw=true,url=" + png + ",name=地图]] then " + gif + " after";
        assertTrue(submit(text));
        assertTrue(submit(text));
        assertEquals(2, uploads.size());
        assertEquals("image,1.png", sources.get(0).getFileName().toString());
        uploads.get(1).complete(new Receipt(b));
        flush();
        assertTrue(sent.isEmpty());
        uploads.get(0).complete(new Receipt(a));
        assertTrue(sent.isEmpty());
        flush();
        assertEquals(Collections.singletonList(text.replace(png, a).replace(gif, b)), sent);
        assertEquals(2, uploads.size());
        assertTrue(failed.isEmpty());
    }

    @Test void retryReusesOnlyUnexpiredReceipts() {
        String text = png + " " + gif;
        submit(text);
        Receipt first = new Receipt(a);
        uploads.get(0).complete(first);
        uploads.get(1).completeExceptionally(new IOException());
        flush();
        assertTrue(sent.isEmpty());
        assertEquals(1, failed.size());
        submit(text);
        assertEquals(3, uploads.size());
        assertEquals(sources.get(1), sources.get(2));
        first.valid = false;
        uploads.get(2).complete(new Receipt(b));
        flush();
        assertTrue(sent.isEmpty());
        submit(text);
        assertEquals(4, uploads.size());
        assertEquals(sources.get(0), sources.get(3));
        uploads.get(3).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(a + " " + b), sent);
    }

    @Test void supersededCancelledAndDisconnectedTasksCannotSignChat() {
        submit(png);
        submit(gif);
        assertTrue(uploads.get(0).isCancelled());
        uploads.get(1).complete(new Receipt(b));
        draft.cancel();
        flush();
        submit(png);
        uploads.get(2).complete(new Receipt(a));
        connection = new Object();
        flush();
        assertTrue(sent.isEmpty());
        assertTrue(failed.isEmpty());
    }

    @Test void escapeKeepsTheFieldUsableAndSuppressesLateCompletions() {
        assertFalse(draft.cancelPending());
        String text = png + " " + gif;
        submit(text);
        uploads.get(0).complete(new Receipt(a));
        assertTrue(draft.cancelPending());
        assertTrue(uploads.get(1).isCancelled());
        assertFalse(draft.cancelPending());
        flush();
        assertTrue(sent.isEmpty());
        assertTrue(failed.isEmpty());
        submit(text);
        uploads.get(2).complete(new Receipt(a));
        uploads.get(3).complete(new Receipt(b));
        assertTrue(draft.cancelPending()); // STORED arrived, but the signed send is still queued
        flush();
        assertTrue(sent.isEmpty());
        assertFalse(submit("edited"));
    }

    @Test void zeroTtlAllowsFreshSubmissionButNeverReuseOnRetry() {
        String text = png + " " + gif;
        submit(text);
        Receipt fresh = new Receipt(a);
        fresh.reusable = false;
        uploads.get(0).complete(fresh);
        uploads.get(1).completeExceptionally(new IOException());
        flush();
        submit(text);
        assertEquals(4, uploads.size());
        uploads.get(2).complete(fresh);
        uploads.get(3).complete(new Receipt(b));
        flush();
        assertEquals(Collections.singletonList(a + " " + b), sent);
    }

    @Test void preservesCommandAndQuotedNameForVanillaDispatch() {
        String command = "/chatimage send \"Wall map\" ";
        submit(command + png);
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(command + a), sent);
        submit("/chatimage url " + gif);
        uploads.get(1).complete(new Receipt(b));
        flush();
        assertEquals("/chatimage url " + b, sent.get(1));
    }

    @Test void clientCommandFallbackOnlyPublishesRemoteUrls() throws Exception {
        String command = "/chatimage send \"Map, \\\"alpha\\\"\" ";
        assertTrue(submit(command + png));
        uploads.get(0).complete(new Receipt(a));
        flush();
        ChatImageDescriptor code = ChatImageCode.parse(ImageAccess.expandImageCommand(sent.get(0)));
        assertEquals(a, code.getUrl());
        assertEquals("Map, \"alpha\"", code.getName());
        String external = "https://example.org/map.png?sig=abc%2B+&k=v";
        assertEquals(external, ChatImageCode.parse(ImageAccess.expandImageCommand("/chatimage url " + external)).getUrl());
        assertEquals("", ImageAccess.expandImageCommand(command + png));
        assertEquals("", ImageAccess.expandImageCommand("/chatimage send " + png));
        assertEquals("", ImageAccess.expandImageCommand(command + draft.select(png, "", "")));
        assertEquals("", ImageAccess.expandImageCommand(command + "invalid"));
        assertEquals("/say hello", ImageAccess.expandImageCommand("/say hello"));
    }

    @Test void absoluteUrlArgumentsAreNeverSentOrOpenedImplicitly() {
        assertTrue(submit("/chatimage url C:\\private\\image.png"));
        assertTrue(submit("/chatimage send \"Map\" /private/image.png"));
        assertTrue(submit("[[CICode,name=Map,url=\\\\host\\share\\image.png]]"));
        assertTrue(submit("[[CICode,url=/tmp/image.png]]"));
        assertTrue(uploads.isEmpty());
        assertTrue(sent.isEmpty());
        assertFalse(submit("See /tmp/image.png"));
        assertFalse(submit("/chatimage url https://example.org/image.png"));
        assertFalse(submit("[[CICode,url=https://example.org/image.png]]"));
    }

    @Test void checksTheFinalCommandMessageAfterUnquotingAndEscaping() {
        int budget = 256 - ChatImageDescriptor.encode(a, "", ChatImageCode.DEFAULT_PREFIX,
                ChatImageCode.DEFAULT_SUFFIX, false).length();
        String name = String.join("", Collections.nCopies(budget / 5, ","))
                + String.join("", Collections.nCopies(budget % 5, "x"));
        String command = "/chatimage send \"" + name + "\" ";
        assertTrue(submit(command + png));
        uploads.get(0).complete(new Receipt(a));
        flush();
        assertEquals(Collections.singletonList(command + a), sent);
        assertTrue(submit("/chatimage send \"" + name + "]\" " + png));
        assertEquals(1, uploads.size());
    }

    @Test void externalImageCommandsCheckTheFinalEscapedMessageOnBothSubmissionPaths() {
        connection = null;
        String base = "https://example.org/";
        String suffix = ",img.png";
        int fixed = ImageAccess.imageCommand(base + suffix, null).length();
        for (int length = 255; length <= 257; length++) {
            String url = base + String.join("", Collections.nCopies(length - fixed, "x")) + suffix;
            String command = "/chatimage url " + url;
            assertEquals(length - 4, command.length());
            assertEquals(length > 256, submit(command));
            String code = ImageAccess.imageCommand(url, null);
            assertEquals(length > 256 ? 0 : length, code.length());
            assertEquals(code, ImageAccess.expandImageCommand(command));
            assertFalse(submit(url));
        }
        String name = String.join("", Collections.nCopies(48, ","));
        assertTrue(submit("/chatimage send \"" + name + "\" https://example.org/a.png"));
        assertEquals("", ImageAccess.imageCommand("https://example.org/a.png", name));
        assertEquals(Collections.nCopies(2, ChatImageFrame.FrameError.DRAFT_TOO_LONG), failed);
        assertTrue(uploads.isEmpty());
    }
}
