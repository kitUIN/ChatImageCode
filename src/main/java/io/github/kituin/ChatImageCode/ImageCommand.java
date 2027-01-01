package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The two image commands, shared by the chat guard and loaders with or without Brigadier. */
final class ImageCommand {
    private static final Pattern COMMAND = Pattern.compile(
            "/chatimage +(?:url|send +(\"(?:[^\"\\\\]|\\\\[\"\\\\])*\"|'(?:[^'\\\\]|\\\\['\\\\])*'|[\\w.+-]+)) +(.+)");
    static final String ABSOLUTE = "[\"']?(?:[a-zA-Z]:)?[/\\\\]";
    private static final Pattern ABSOLUTE_ARGUMENT = Pattern.compile(ABSOLUTE);
    private static final Pattern LOCAL_COMMAND = Pattern.compile(
            "(?i)^/?chatimage\\s+(?:url|send)\\s+.*?(?<=\\s)" + ABSOLUTE);

    final String url;
    private final String name;

    private ImageCommand(String url, String name) {
        this.url = url;
        this.name = name;
    }

    static ImageCommand parse(String text) {
        Matcher command = COMMAND.matcher(text);
        if (!command.matches()) return null;
        return new ImageCommand(command.group(2), commandName(command.group(1)));
    }

    // Brigadier's suggestion context may omit the initial slash and be incomplete.
    static boolean hasLocalArgument(String trimmed) {
        Matcher command = COMMAND.matcher(trimmed);
        if (command.matches()) return ABSOLUTE_ARGUMENT.matcher(command.group(2)).lookingAt();
        return LOCAL_COMMAND.matcher(trimmed).find();
    }

    // Brigadier removes quotes and escapes before the name is CICode-escaped.
    private static String commandName(String name) {
        if (name == null) return ChatImageCode.DEFAULT_NAME;
        char quote = name.charAt(0);
        if (quote != '"' && quote != '\'') return name;
        return name.substring(1, name.length() - 1).replace("\\" + quote, String.valueOf(quote)).replace("\\\\", "\\");
    }

    static String encode(String url, String name) {
        return ChatImageDescriptor.encode(url == null ? "" : url, name == null ? ChatImageCode.DEFAULT_NAME : name,
                ChatImageCode.DEFAULT_PREFIX, ChatImageCode.DEFAULT_SUFFIX, false);
    }

    String encode() {
        return encode(url, name);
    }

    private static boolean validUrl(String url) {
        try {
            return !"file".equalsIgnoreCase(ChatImageDescriptor.parseUri(url).getScheme());
        } catch (InvalidChatImageCodeException invalid) {
            return false;
        }
    }

    static String publishable(String url, String name) {
        if (!validUrl(url)) return "";
        String code = encode(url, name);
        return code.length() > DraftMessage.MAX_MESSAGE || ImageAccess.containsLocalUri(code) ? "" : code;
    }

    /** Let the chat screen keep invalid input editable before the command dispatcher takes over. */
    static ChatImageFrame.FrameError error(String message) {
        if (message == null) return null;
        String trimmed = message.trim();
        if (!trimmed.startsWith("/chatimage ")) return null;
        ImageCommand command = parse(trimmed);
        if (command == null) return null;
        if (!validUrl(command.url)) return ChatImageFrame.FrameError.INVALID_URL;
        return command.encode().length() > DraftMessage.MAX_MESSAGE ? ChatImageFrame.FrameError.DRAFT_TOO_LONG : null;
    }

    static String expand(String message) {
        if (ImageAccess.containsLocalUri(message)) return "";
        ImageCommand command = parse(message.trim());
        return command == null ? message : publishable(command.url, command.name);
    }
}
