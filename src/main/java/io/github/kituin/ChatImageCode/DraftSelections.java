package io.github.kituin.ChatImageCode;

import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Screen-local mapping between opaque field tokens and selected file URIs. */
final class DraftSelections {
    private static final Pattern PLACEHOLDER = Pattern.compile(
            "ci-draft://[a-f0-9]{26}\\." + ImageAccess.EXTENSIONS + "(?=$|[\\s,\\]\"'])");
    // Only accepts the two forms produced by the clipboard/drop formatter.
    private static final Pattern SELECTION = Pattern.compile(
            "(?i)\\[\\[CICode,url=(file:///[^\\s\\]]+\\." + ImageAccess.EXTENSIONS + ")\\]\\]"
                    + "| ?(file:///[^\\s\\]]+\\." + ImageAccess.EXTENSIONS + ")(?= |$)");

    private final Map<String, String> selections = new HashMap<>();
    private final Supplier<Object> playConnection;
    private final Consumer<ChatImageFrame.FrameError> failed;
    private Object selectionConnection;

    DraftSelections(Supplier<Object> playConnection, Consumer<ChatImageFrame.FrameError> failed) {
        this.playConnection = playConnection;
        this.failed = failed;
    }

    String select(String formatted, String field, String highlighted, int selectionStart, boolean autoUseFileName,
                  String submitted) {
        Matcher files = SELECTION.matcher(formatted);
        Map<String, String> added = new HashMap<>();
        boolean command = field.trim().startsWith("/chatimage ");
        if (command && selectionStart < 0 && highlighted.isEmpty()) selectionStart = field.length();
        int selectionEnd = selectionStart + highlighted.length();
        boolean positioned = selectionStart >= 0 && selectionStart <= field.length() - highlighted.length();
        StringBuilder insertion = new StringBuilder();
        int start = 0;
        while (files.find()) {
            if (files.start() != start || (command && !added.isEmpty())) break;
            boolean code = files.group(1) != null;
            String url = files.group(code ? 1 : 2);
            String ext = url.substring(url.lastIndexOf('.')).toLowerCase(Locale.ROOT);
            String token = "ci-draft://" + UUID.randomUUID().toString().replace("-", "").substring(0, 26) + ext;
            added.put(token, url);
            if (code && !command) {
                insertion.append(ImageCommand.encode(token, autoUseFileName ? displayName(url) : null));
            } else {
                if (start > 0 || (positioned && selectionStart > 0
                        && !Character.isWhitespace(field.charAt(selectionStart - 1)))) insertion.append(' ');
                insertion.append(token);
                if (!command && positioned && files.end() == formatted.length() && selectionEnd < field.length()
                        && !Character.isWhitespace(field.charAt(selectionEnd))) insertion.append(' ');
            }
            if (insertion.length() > DraftMessage.MAX_MESSAGE - field.length() + highlighted.length()) {
                // Retry the whole batch without optional names before registering any tokens.
                if (autoUseFileName && !command) return select(formatted, field, highlighted, selectionStart, false, submitted);
                failed.accept(ChatImageFrame.FrameError.DRAFT_TOO_LONG);
                return highlighted;
            }
            start = files.end();
        }
        if (start != formatted.length() || added.isEmpty()) {
            failed.accept(ChatImageFrame.FrameError.INVALID_URL);
            return highlighted;
        }
        Object current = playConnection.get();
        if (current != selectionConnection) selections.clear();
        selectionConnection = current;
        // An accepted replacement removes only the selected occurrence, never other copies of the token.
        String retained = positioned ? field.substring(0, selectionStart) + insertion + field.substring(selectionEnd) : field;
        selections.keySet().removeIf(token -> !retained.contains(token) && (submitted == null || !submitted.contains(token)));
        selections.putAll(added);
        return insertion.toString();
    }

    String tokenFor(String fileUri) {
        for (Map.Entry<String, String> entry : selections.entrySet()) {
            if (entry.getValue().equals(fileUri)) return entry.getKey();
        }
        return null;
    }

    private static String displayName(String url) {
        try {
            // Decode the URI once. URLDecoder would change literal '+' characters to spaces.
            String path = URI.create(url).getPath();
            int start = path.lastIndexOf('/') + 1;
            int end = path.lastIndexOf('.');
            if (end <= start) return null;
            String name = path.substring(start, end);
            if (name.trim().isEmpty() || DraftMessage.containsLocalUri(name)) return null;
            return name;
        } catch (IllegalArgumentException malformed) {
            // The submission guard will reject malformed file URIs.
            return null;
        }
    }

    String expand(String text, Object current) {
        Matcher tokens = PLACEHOLDER.matcher(text);
        StringBuffer expanded = new StringBuffer();
        while (tokens.find()) {
            String url = selections.get(tokens.group());
            if (current == null || current != selectionConnection || url == null) throw new IllegalArgumentException();
            tokens.appendReplacement(expanded, Matcher.quoteReplacement(url));
        }
        return tokens.appendTail(expanded).toString();
    }

    void clear() {
        selections.clear();
        selectionConnection = null;
    }
}
