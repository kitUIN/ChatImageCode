package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static io.github.kituin.ChatImageCode.ChatImageCodeInstance.createBuilder;

public class ChatImageCodeTool {
    public static final List<String> passKeys = new ArrayList<>(Arrays.asList(
            "chat.type.text",
            "chat.type.emote",
            "chat.type.announcement",
            "commands.message.display.incoming",
            "commands.message.display.outgoing"
    ));
    public static final Pattern cicodesPattern = Pattern.compile("(" + ChatImageCode.pattern.pattern() + ")");
    public static final Pattern cqPattern = Pattern.compile("\\[CQ:image,(.*?)\\]");
    public static final Pattern uriPattern = Pattern.compile(
            "(?<![\\w@./:-])(?:ci://[0-9a-f]{32}\\.[a-z]+(?![\\w/?#-]|\\.\\w)"
                    + "|(?:file://|(?:https?://(?:[\\w.-]+|\\[[\\da-f:.]+\\])|[\\w.-]+\\.[a-z]{2,})(?::\\d{1,5})?)"
                    + "/[^\\s<>\"?#]*?\\.(?:png!thumbnail|bmp|png|jpe?g|gif|ico|webp)(?![\\w/]|\\.\\w)"
                    + "(?:[?#][\\w%=&+~./:?#@$!*-]*)?)",
            Pattern.CASE_INSENSITIVE);

    public static boolean checkKey(String key) {
        return passKeys.contains(key);
    }

    public static void buildMsg(List<Object> texts, Consumer<String> appendString, Consumer<ChatImageCode> appendCode) {
        for (Object obj : texts) {
            if (obj instanceof String) appendString.accept((String) obj);
            else if (obj instanceof ChatImageCode) appendCode.accept((ChatImageCode) obj);
        }
    }

    /**
     * Emit text and validated image descriptors in order, with no client or I/O
     * dependencies. Malformed codes stay visible as their original text.
     */
    public static void parseMessage(String text, boolean recognizeCq, boolean recognizeUris,
                                    Consumer<String> onText, Consumer<ChatImageDescriptor> onImage) {
        emit(text, MessageParser.scan(text, new ParseOptions(recognizeCq, recognizeUris)), onText, onImage);
    }

    private static void emit(String text, List<ImageMatch> matches, Consumer<String> onText,
                             Consumer<ChatImageDescriptor> onImage) {
        int last = 0;
        for (ImageMatch match : matches) {
            if (last < match.getStart()) onText.accept(text.substring(last, match.getStart()));
            onImage.accept(match.getDescriptor());
            last = match.getEnd();
        }
        if (last < text.length()) onText.accept(text.substring(last));
    }

    /** Legacy entry point. Decodes and loads images using the installed adapter. */
    public static List<Object> sliceMsg(String checkedText, boolean isSelf, ChatImageBoolean allString,
                                        Consumer<Exception> logger) {
        List<Object> parts = new ArrayList<>();
        allString.setValue(true);
        emit(checkedText, MessageParser.scan(checkedText, true, false, null, logger), parts::add, image -> {
            parts.add(createBuilder().setIsSelf(isSelf).fromDescriptor(image).build());
            allString.setValue(false);
        });
        return parts;
    }

    /** Legacy conversion to CICode syntax. New callers can use the original CQ ranges directly. */
    public static String checkCQCode(String checkedText) {
        List<ImageMatch> matches = MessageParser.scan(checkedText, false, true, null, null);
        if (matches.isEmpty()) return checkedText;
        StringBuilder output = new StringBuilder();
        emit(checkedText, matches, output::append, output::append);
        return output.toString();
    }

    /** Expand the existing mutable list in place, as expected by older loaders. */
    public static List<Object> checkImageUri(List<Object> texts, boolean isSelf, ChatImageBoolean allString) {
        // Keep this direct field read for the 26.x ImageUriMixin redirect.
        Pattern pattern = uriPattern;
        List<Object> parts = new ArrayList<>(texts.size());
        for (Object obj : texts) {
            if (obj instanceof String) {
                String text = (String) obj;
                emit(text, MessageParser.scan(text, false, false, pattern, null), parts::add, image -> {
                    parts.add(createBuilder().setIsSelf(isSelf).fromDescriptor(image).build());
                    allString.setValue(false);
                });
            } else {
                if (obj instanceof ChatImageCode) allString.setValue(false);
                parts.add(obj);
            }
        }
        if (parts.equals(texts)) return texts;
        if (parts.size() == texts.size()) {
            Collections.copy(texts, parts);
        } else {
            texts.clear();
            texts.addAll(parts);
        }
        return texts;
    }
}
