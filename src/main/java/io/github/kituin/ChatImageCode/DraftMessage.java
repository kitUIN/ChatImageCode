package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A validated snapshot of the literal text and ordered attachment slots of one submission. */
final class DraftMessage {
    static final int MAX_MESSAGE = 256;
    // A plain URI pasted against a preceding word must still be stopped, even if
    // it lacks the separator required to upload it. Leave profile:// etc. alone.
    private static final Pattern LOCAL_URI = Pattern.compile("(?i)ci-draft:|file:///|(?<![\\w])file:[/\\\\]");
    private static final Pattern FILE = Pattern.compile(
            "(?i)(?<![^\\s=\"'])file:///[^\\r\\n\"<>]*?\\." + ImageAccess.EXTENSIONS + "(?=$|[\\s,\\]\"'])");
    private static final Pattern URL_FIELD = Pattern.compile("\\s*url\\s*=\\s*");
    private static final Pattern ABSOLUTE_URL = Pattern.compile(",\\s*url\\s*=\\s*" + ImageCommand.ABSOLUTE);

    final List<Path> paths;
    private final List<String> literals;

    private DraftMessage(List<Path> paths, List<String> literals) {
        this.paths = Collections.unmodifiableList(paths);
        this.literals = literals;
    }

    static boolean containsLocalUri(String message) {
        if (message == null) return false;
        if (LOCAL_URI.matcher(message).find()) return true;
        // Raw paths in an image URL are invalid drafts, never permission to read the file
        // and never a fallback message to transmit. Leave ordinary conversation untouched.
        int start = message.indexOf("[[CICode,");
        while (start >= 0) {
            int end = message.indexOf("]]", start);
            if (ABSOLUTE_URL.matcher(message).region(start, end < 0 ? message.length() : end).find()) return true;
            if (end < 0) break;
            start = message.indexOf("[[CICode,", end + 2);
        }
        return ImageCommand.hasLocalArgument(message.trim());
    }

    /** Return null if the final message is too long. Malformed inputs never yield a partial draft. */
    static DraftMessage parse(String text) throws InvalidChatImageCodeException {
        List<Path> paths = new ArrayList<>();
        List<String> literals = new ArrayList<>();
        List<String> placeholders = new ArrayList<>();
        Matcher marker = LOCAL_URI.matcher(text);
        Matcher files = FILE.matcher(text);
        String trimmed = text.trim();
        ImageCommand command = ImageCommand.parse(trimmed);
        if (trimmed.startsWith("/") && command == null) throw new IllegalArgumentException();

        int offset = 0;
        while (files.find()) {
            if (!marker.find() || marker.start() != files.start()) throw new IllegalArgumentException();
            String url = files.group();
            // A path in a display name is never permission to read the file.
            if (command != null && !url.equals(command.url)) throw new IllegalArgumentException();
            paths.add(attachmentPath(text, files.start(), url));
            literals.add(text.substring(offset, files.start()));
            offset = files.end();
            String ext = url.substring(url.lastIndexOf('.')).toLowerCase(Locale.ROOT);
            placeholders.add("ci://00000000000000000000000000000000" + ext);
        }
        if (paths.isEmpty() || marker.find()) throw new IllegalArgumentException();
        literals.add(text.substring(offset));
        DraftMessage draft = new DraftMessage(paths, literals);
        String preview = draft.render(placeholders);
        if (containsLocalUri(preview)) throw new IllegalArgumentException();
        if (preview.length() > MAX_MESSAGE) return null;
        if (command != null) {
            ImageCommand ready = ImageCommand.parse(preview.trim());
            if (ready == null || paths.size() != 1 || !ImageAccess.isAttachment(ready.url)) {
                throw new IllegalArgumentException();
            }
            if (ready.encode().length() > MAX_MESSAGE) return null;
        }
        validateTags(preview);
        return draft;
    }

    private static Path attachmentPath(String text, int start, String url) throws InvalidChatImageCodeException {
        URI uri = ChatImageDescriptor.parseUri(url);
        if (uri.getPath().startsWith("//")) throw new IllegalArgumentException();
        int code = text.lastIndexOf("[[CICode,", start);
        if (code > text.lastIndexOf("]]", start)) {
            int key = text.lastIndexOf(',', start) + 1;
            if (!URL_FIELD.matcher(text).region(key, start).matches()) throw new IllegalArgumentException();
            Matcher tag = ChatImageCode.pattern.matcher(text).region(code, text.length());
            if (!tag.lookingAt() || !ChatImageDescriptor.parseFields(tag.group(1)).getUri().equals(uri)) {
                throw new IllegalArgumentException();
            }
        } else if (start > 0) {
            // Never turn a URL query parameter into permission to read a file.
            int before = start - 1;
            char separator = text.charAt(before);
            if (separator == '\'' || separator == '"') before--;
            if (before >= 0 && !Character.isWhitespace(text.charAt(before))) throw new IllegalArgumentException();
        }
        Path path = Paths.get(uri).normalize();
        if (!path.isAbsolute()) throw new IllegalArgumentException();
        return path;
    }

    private static void validateTags(String ready) throws InvalidChatImageCodeException {
        Matcher tags = ChatImageCode.pattern.matcher(ready);
        int from = 0;
        while (tags.find()) {
            if (ready.indexOf("[[CICode,", from) != tags.start()) throw new IllegalArgumentException();
            ChatImageDescriptor.parseFields(tags.group(1));
            from = tags.end();
        }
        if (ready.indexOf("[[CICode,", from) >= 0) throw new IllegalArgumentException();
    }

    /** Reuse the exact slot boundaries validated before starting the uploads. */
    String render(List<String> references) {
        if (references.size() != paths.size()) throw new IllegalArgumentException();
        StringBuilder text = new StringBuilder(literals.get(0));
        for (int i = 0; i < references.size(); i++) {
            text.append(references.get(i)).append(literals.get(i + 1));
        }
        return text.toString();
    }
}
