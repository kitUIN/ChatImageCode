package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Finds images without loading them, rewriting the input or consulting client state. */
public final class MessageParser {
    private static final String CICODE = "[[CICode,";
    private static final String CQ = "[CQ:image,";

    private MessageParser() {}

    /** Cheap candidate test for a complete text run. A true result still requires validation. */
    public static boolean mayContainImage(String text, ParseOptions options) {
        return text.contains(CICODE) || (options.recognizeCq && text.contains(CQ))
                || (options.recognizeUris && text.indexOf('/') >= 0 && text.indexOf('.') >= 0);
    }

    /** Returns ordered, non-overlapping matches. Unmatched ranges stay verbatim, including invalid tags. */
    public static List<ImageMatch> scan(String text, ParseOptions options) {
        if (!mayContainImage(text, options)) return Collections.emptyList();
        return scan(text, true, options.recognizeCq, options.recognizeUris ? ChatImageCodeTool.uriPattern : null, null);
    }

    // The legacy conversion methods can request just one syntax and report invalid CICodes.
    static List<ImageMatch> scan(String text, boolean recognizeCi, boolean recognizeCq,
                                 Pattern uriPattern, Consumer<Exception> logger) {
        List<ImageMatch> matches = new ArrayList<>();
        Matcher uri = uriPattern == null ? null : uriPattern.matcher(text);
        int plain = 0;
        int search = 0;
        int start;
        while ((start = text.indexOf('[', search)) >= 0) {
            boolean ci = text.startsWith(CICODE, start);
            if (!ci && !text.startsWith(CQ, start)) {
                search = start + 1;
                continue;
            }
            if (uri != null && start > plain) scanUris(uri.region(plain, start), matches);
            // Reserve the whole tag before validating it. A disabled, malformed or unfinished
            // tag must never expose its URL to the less specific bare-link recognizer.
            Matcher tag = (ci ? ChatImageCode.pattern : ChatImageCodeTool.cqPattern).matcher(text);
            if (!tag.region(start, text.length()).lookingAt()) {
                plain = text.length();
                break;
            }
            plain = tag.end();
            search = plain;
            if (ci ? !recognizeCi : !recognizeCq) continue;
            try {
                ChatImageDescriptor image = ci ? ChatImageDescriptor.parseFields(tag.group(1)) : parseCq(tag.group(1));
                if (image != null) {
                    matches.add(new ImageMatch(start, plain, ci ? ImageMatch.Type.CICODE : ImageMatch.Type.CQ, image));
                }
            } catch (InvalidChatImageCodeException invalid) {
                if (logger != null) logger.accept(invalid);
            }
        }
        if (uri != null && plain < text.length()) scanUris(uri.region(plain, text.length()), matches);
        return matches.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(matches);
    }

    private static ChatImageDescriptor parseCq(String fields) throws InvalidChatImageCodeException {
        for (String field : fields.split(",")) {
            int separator = field.indexOf('=');
            if (separator < 0 || !"url".equals(field.substring(0, separator).trim())) continue;
            String url = field.substring(separator + 1).replace("&#44;", ",")
                    .replace("&#91;", "[").replace("&#93;", "]").replace("&amp;", "&");
            return ChatImageDescriptor.fromUrl(url);
        }
        return null;
    }

    private static void scanUris(Matcher uri, List<ImageMatch> matches) {
        while (uri.find()) {
            String url = uri.group();
            if (!url.contains("://")) url = "https://" + url;
            try {
                matches.add(new ImageMatch(uri.start(), uri.end(), ImageMatch.Type.URI, ChatImageDescriptor.fromUrl(url)));
            } catch (InvalidChatImageCodeException ignored) {
                // Preserve text that only resembles a supported URL.
            }
        }
    }
}
