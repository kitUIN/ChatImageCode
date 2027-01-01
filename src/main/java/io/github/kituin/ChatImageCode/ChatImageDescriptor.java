package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;

import java.net.URI;
import java.net.URISyntaxException;

import static io.github.kituin.ChatImageCode.ChatImageCode.DEFAULT_NAME;
import static io.github.kituin.ChatImageCode.ChatImageCode.DEFAULT_PREFIX;
import static io.github.kituin.ChatImageCode.ChatImageCode.DEFAULT_SUFFIX;

/**
 * Immutable CICode data. Parsing and encoding never consult the client, the cache
 * or the filesystem. File URLs stay URIs even on a different operating system.
 */
public final class ChatImageDescriptor {
    private final URI uri;
    private final String name;
    private final String prefix;
    private final String suffix;
    private final boolean nsfw;

    private ChatImageDescriptor(URI uri, String name, String prefix, String suffix, boolean nsfw) {
        this.uri = uri;
        this.name = name;
        this.prefix = prefix;
        this.suffix = suffix;
        this.nsfw = nsfw;
    }

    public String getUrl() {
        return uri.toString();
    }

    public URI getUri() {
        return uri;
    }

    public String getName() {
        return name;
    }

    public String getPrefix() {
        return prefix;
    }

    public String getSuffix() {
        return suffix;
    }

    public boolean isNsfw() {
        return nsfw;
    }

    public static ChatImageDescriptor fromUrl(String url) throws InvalidChatImageCodeException {
        return new ChatImageDescriptor(parseUri(url), DEFAULT_NAME, DEFAULT_PREFIX, DEFAULT_SUFFIX, false);
    }

    static URI parseUri(String url) throws InvalidChatImageCodeException {
        if (url == null || url.trim().isEmpty()) {
            throw new InvalidChatImageCodeException("Missing image URL");
        }
        try {
            URI uri = new URI(url.trim().replace('\\', '/').replace(" ", "%20"));
            if (ImageAccess.isAttachment(uri.toString())) return uri;
            if ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) {
                if (uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535) {
                    return uri;
                }
            } else if ("file".equalsIgnoreCase(uri.getScheme()) && uri.getAuthority() == null
                    && uri.getQuery() == null && uri.getFragment() == null
                    && uri.getPath() != null && uri.getPath().startsWith("/")) {
                return uri;
            }
        } catch (URISyntaxException ignored) {
            // Keep URL parameters and local paths out of parse errors.
        }
        throw new InvalidChatImageCodeException("Invalid image URL");
    }

    static ChatImageDescriptor parseFields(String fields) throws InvalidChatImageCodeException {
        String url = null;
        String name = DEFAULT_NAME;
        String prefix = DEFAULT_PREFIX;
        String suffix = DEFAULT_SUFFIX;
        boolean nsfw = false;
        for (String field : fields.split(",", -1)) {
            int equals = field.indexOf('=');
            if (equals <= 0) {
                throw new InvalidChatImageCodeException("Expected a CICode key=value pair");
            }
            String key = field.substring(0, equals).trim();
            String value = unescape(field.substring(equals + 1));
            switch (key) {
                case "":
                    throw new InvalidChatImageCodeException("Missing CICode key");
                case "url":
                    if (url != null) throw new InvalidChatImageCodeException("Duplicate image URL");
                    url = value;
                    break;
                case "name":
                    name = value;
                    break;
                case "pre":
                case "prefix":
                    prefix = value;
                    break;
                case "suf":
                case "suffix":
                    suffix = value;
                    break;
                case "nsfw":
                    if (!"true".equalsIgnoreCase(value.trim()) && !"false".equalsIgnoreCase(value.trim())) {
                        throw new InvalidChatImageCodeException("Expected true or false for nsfw");
                    }
                    nsfw = Boolean.parseBoolean(value.trim());
                    break;
                default:
                    // Ignore extension fields from newer clients.
                    break;
            }
        }
        return new ChatImageDescriptor(parseUri(url), name, prefix, suffix, nsfw);
    }

    // Escape only the wire delimiters and literal numeric entities. URL percent
    // escapes, query separators and legacy Windows backslashes must stay intact.
    private static String escape(String value) {
        String escaped = value.replace("&#", "&#38;#").replace(",", "&#44;");
        if (escaped.contains("]]") || escaped.endsWith("]")) {
            escaped = escaped.replace("]", "&#93;");
        }
        return escaped;
    }

    private static String unescape(String value) {
        return value.replace("&#44;", ",").replace("&#93;", "]").replace("&#38;#", "&#");
    }

    static String encode(String url, String name, String prefix, String suffix, boolean nsfw) {
        StringBuilder code = new StringBuilder("[[CICode");
        if (nsfw) code.append(",nsfw=true");
        if (!DEFAULT_NAME.equals(name)) code.append(",name=").append(escape(name));
        if (!DEFAULT_PREFIX.equals(prefix)) code.append(",pre=").append(escape(prefix));
        if (!DEFAULT_SUFFIX.equals(suffix)) code.append(",suf=").append(escape(suffix));
        return code.append(",url=").append(escape(url)).append("]]").toString();
    }

    @Override
    public String toString() {
        return encode(getUrl(), name, prefix, suffix, nsfw);
    }
}
