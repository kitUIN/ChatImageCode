package io.github.kituin.ChatImageCode;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;

import java.io.File;
import java.net.URI;
import java.nio.file.Paths;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.github.kituin.ChatImageCode.ChatImageCodeInstance.CLIENT_ADAPTER;


/**
 * @author kitUIN
 */
public class ChatImageCode {
    public static final Pattern pattern = Pattern.compile("\\[\\[CICode,(.*?)\\]\\](?!\\])");

    private String url = "";
    private boolean nsfw = false;
    public static final String DEFAULT_NAME = "codename.chatimage.default";
    public static final String DEFAULT_PREFIX = "[";
    public static final String DEFAULT_SUFFIX = "]";

    private String name = DEFAULT_NAME;

    private String prefix = DEFAULT_PREFIX;
    private String suffix = DEFAULT_SUFFIX;
    private boolean isSelf = false;
    private final long timestamp;
    private String fileUrl;
    private boolean prepared;

    private ChatImageCode() {
        this.timestamp = System.currentTimeMillis();
    }

    private ChatImageCode(ChatImageCode source) {
        this();
        this.url = source.url;
        this.fileUrl = source.fileUrl;
        this.prepared = source.prepared;
        this.name = source.name;
        this.prefix = source.prefix;
        this.suffix = source.suffix;
        this.nsfw = source.nsfw;
        this.isSelf = source.isSelf;
    }

    /**
     * Parse the first CICode in text without starting any image request.
     * Call {@link Builder#fromDescriptor(ChatImageDescriptor)} to load it.
     */
    public static ChatImageDescriptor parse(String text) throws InvalidChatImageCodeException {
        if (text != null) {
            Matcher matcher = pattern.matcher(text);
            if (matcher.find()) return ChatImageDescriptor.parseFields(matcher.group(1));
        }
        throw new InvalidChatImageCodeException("Missing CICode");
    }

    /** Accept only a single CICode occupying the entire input, as required for a text tooltip. */
    public static ChatImageDescriptor parseExact(String text) throws InvalidChatImageCodeException {
        if (text != null) {
            Matcher matcher = pattern.matcher(text);
            // matches() would let the reluctant field capture grow across adjacent tags.
            if (matcher.lookingAt() && matcher.end() == text.length()) {
                return ChatImageDescriptor.parseFields(matcher.group(1));
            }
        }
        throw new InvalidChatImageCodeException("Expected one complete CICode");
    }

    /** Create a displayable message without touching the cache or starting a request. */
    public static ChatImageCode lazy(String text) throws InvalidChatImageCodeException {
        return lazy(parse(text));
    }

    public static ChatImageCode lazy(ChatImageDescriptor descriptor) {
        return lazy(descriptor, false);
    }

    public static ChatImageCode lazy(ChatImageDescriptor descriptor, boolean isSelf) {
        ChatImageCode code = new ChatImageCode();
        code.isSelf = isSelf;
        code.prepare(descriptor);
        return code;
    }

    /** Per-screen last-value cache for loaders which encode hover events as plain text. */
    public static final class Hover {
        private String text;
        private ChatImageCode code;

        /** Returns null for ordinary text. Both matches and misses are reused across frames. */
        public ChatImageCode resolve(String encoded) {
            if (encoded == null) {
                clear();
            } else if (!encoded.equals(text)) {
                text = encoded;
                code = null;
                if (encoded.startsWith("[[CICode,")) {
                    try {
                        code = lazy(parseExact(encoded));
                    } catch (InvalidChatImageCodeException ignored) {
                        // A malformed tag is still a valid vanilla tooltip.
                    }
                }
            }
            return code;
        }

        public void clear() {
            text = null;
            code = null;
        }
    }

    public boolean canPreview(boolean allowNsfw) {
        return !nsfw || allowNsfw || ClientStorage.ContainNsfw(getUrl())
                || (fileUrl != null && ClientStorage.ContainNsfw(url));
    }

    /**
     * Call before getFrame() on hover. False means confirmation is needed.
     * Failures belong to the session cache. A missing channel may become available later.
     */
    public boolean load(boolean allowNsfw) {
        if (!canPreview(allowNsfw)) return false;
        if (CLIENT_ADAPTER != null && ClientStorage.cache().needsRequest(getUrl())) {
            if (!prepared) {
                try {
                    prepare(ChatImageDescriptor.parseUri(url));
                } catch (InvalidChatImageCodeException invalid) {
                    invalidUrl(url);
                    return true;
                }
            }
            ClientLoadImage();
        }
        return true;
    }

    /**
     * Load Texture from cache
     *
     * @return Identifier
     */
    public ChatImageFrame getFrame() {
        if (this.url.isEmpty()) return new ChatImageFrame(ChatImageFrame.FrameError.ILLEGAL_CICODE_ERROR);
        ChatImageFrame frame = ClientStorage.getImage(this.getUrl());
        if (frame == null) return new ChatImageFrame(ChatImageFrame.FrameError.LOADING);
        return frame;
    }


    /** The cache key, which is a native filesystem path for loaded local images. */
    public String getUrl() {
        return fileUrl == null ? url : fileUrl;
    }

    /** The URI used in chat and JSON, even when the cache uses a native path. */
    public String getOriginalUrl() {
        return url;
    }

    public void checkUrl(String url) {
        try {
            prepare(ChatImageDescriptor.parseUri(url));
            ClientLoadImage();
        } catch (InvalidChatImageCodeException e) {
            invalidUrl(url);
        }
    }

    private void invalidUrl(String value) {
        url = value == null ? "" : value;
        fileUrl = null;
        prepared = false;
        if (!url.isEmpty()) ClientStorage.AddImageError(url, ChatImageFrame.FrameError.INVALID_URL);
    }

    private void prepare(ChatImageDescriptor descriptor) {
        name = descriptor.getName();
        prefix = descriptor.getPrefix();
        suffix = descriptor.getSuffix();
        nsfw = descriptor.isNsfw();
        prepare(descriptor.getUri());
    }

    private void prepare(URI uri) {
        prepared = true;
        url = uri.toString();
        fileUrl = null;
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            try {
                fileUrl = Paths.get(uri).toString();
            } catch (IllegalArgumentException e) {
                // A foreign platform's file URI can be valid on the sender.
                prepared = false;
            }
        }
    }

    private void ClientLoadImage() {
        IClientAdapter adapter = CLIENT_ADAPTER;
        if (adapter == null) return;
        if (!prepared) {
            invalidUrl(url);
            return;
        }
        if (ClientStorage.ContainImageAndCheck(getUrl())) return;
        if (ImageAccess.isAttachment(url)) {
            ImageAccess.loadAttachment(url);
            return;
        }
        adapter.checkCachePath();
        if (fileUrl == null) {
            if (!HttpImageHandler.request(url)) {
                ClientStorage.AddImageError(url, ChatImageFrame.FrameError.INVALID_URL);
            }
        } else {
            File file = new File(fileUrl);
            boolean fileExist = ImageAccess.allowLocal(file) && file.exists();
            if (fileExist) FileImageHandler.loadFile(fileUrl);
            else ClientStorage.AddImageError(fileUrl, ChatImageFrame.FrameError.INVALID_URL);
        }
    }

    public void retry() {
        ClientStorage.cache().clearError(getUrl());
        checkUrl(this.url);
    }

    @Override
    public String toString() {
        return ChatImageDescriptor.encode(url, name, prefix, suffix, nsfw);
    }

    public String getName() {
        return this.name;
    }

    public boolean isNsfw() {
        return nsfw;
    }

    public boolean isSendFromSelf() {
        return isSelf;
    }

    public String getPrefix() {
        return prefix;
    }

    public String getSuffix() {
        return suffix;
    }

    public boolean isTimeout() {
        IClientAdapter adapter = CLIENT_ADAPTER;
        return adapter != null && System.currentTimeMillis() > timestamp + 1000L * adapter.getTimeOut();
    }


    /**
     * 构造悬浮图片样式的抽象类文本
     *
     * @param newText             字符串文本的新建
     * @param newTranslatableText 翻译文本的新建
     * @param appendText          抽象类文本的添加
     * @param <Mutable>           抽象类文本
     * @return 抽象类文本
     */
    public <Mutable> Mutable messageFromCode(Function<String, Mutable> newText,
                                             Function<String, Mutable> newTranslatableText,
                                             BiFunction<Mutable, Mutable, Mutable> appendText) {
        Mutable t = newText.apply(prefix);
        if (DEFAULT_NAME.equals(name)) {
            appendText.apply(t, newTranslatableText.apply(name));
        } else {
            appendText.apply(t, newText.apply(name));
        }
        appendText.apply(t, newText.apply(suffix));
        return t;
    }


    /**
     * 反序列化CICode
     *
     * @param json CICode JSON模式
     * @return CICode
     */
    public static ChatImageCode fromJson(JsonElement json) {
        JsonObject jsonObject = json.getAsJsonObject();
        ChatImageCode.Builder builder = ChatImageCodeInstance.createBuilder();
        if (jsonObject.has("url")) {
            builder.setUrlForce(jsonObject.get("url").getAsString());
        }
        if (jsonObject.has("name")) {
            builder.setName(jsonObject.get("name").getAsString());
        }
        if (jsonObject.has("prefix")) {
            builder.setPrefix(jsonObject.get("prefix").getAsString());
        }
        if (jsonObject.has("suffix")) {
            builder.setSuffix(jsonObject.get("suffix").getAsString());
        }
        if (jsonObject.has("nsfw")) {
            builder.setNsfw(jsonObject.get("nsfw").getAsBoolean());
        }
        return builder.build();
    }

    /**
     * 序列化CICode
     *
     * @param code CICode
     * @return CICode JSON模式
     */
    public static JsonElement toJson(ChatImageCode code) {
        JsonObject jsonObject = new JsonObject();
        if (!code.getName().equals(DEFAULT_NAME)) jsonObject.addProperty("name", code.getName());
        if (!code.getPrefix().equals(DEFAULT_PREFIX)) jsonObject.addProperty("prefix", code.getPrefix());
        if (!code.getSuffix().equals(DEFAULT_SUFFIX)) jsonObject.addProperty("suffix", code.getSuffix());
        jsonObject.addProperty("url", code.getOriginalUrl());
        if (code.isNsfw()) jsonObject.addProperty("nsfw", code.isNsfw());
        return jsonObject;
    }

    public static class Builder {
        private final ChatImageCode code;

        public Builder() {
            this.code = new ChatImageCode();
        }

        public ChatImageCode build() {
            return new ChatImageCode(code);
        }

        /**
         * 从字符串 加载 {@link ChatImageCode}
         *
         * @param ciCode 字符串模式的 {@link ChatImageCode}
         * @return {@link ChatImageCode}
         * @throws InvalidChatImageCodeException 识别失败
         */
        public Builder fromCode(String ciCode) throws InvalidChatImageCodeException {
            return fromDescriptor(parse(ciCode));
        }

        /** Load an already validated image using the installed client adapter. */
        public Builder fromDescriptor(ChatImageDescriptor descriptor) {
            code.prepare(descriptor);
            code.ClientLoadImage();
            return this;
        }

        /**
         * 设置name
         *
         * @param name name
         * @return {@link Builder}
         */
        public Builder setName(String name) {
            if (name != null) code.name = name;
            return this;
        }

        /**
         * 设置url
         *
         * @param url url
         * @return {@link Builder}
         */
        public Builder setUrl(String url) {
            code.checkUrl(url);
            return this;
        }

        /** Store a wire URL without loading it (commands and JSON deserialization). */
        public Builder setUrlForce(String url) {
            code.url = url == null ? "" : url;
            code.fileUrl = null;
            code.prepared = false;
            return this;
        }

        /**
         * 设置nsfw
         *
         * @param nsfw 是否时nsfw
         * @return {@link Builder}
         */
        public Builder setNsfw(boolean nsfw) {
            code.nsfw = nsfw;
            return this;
        }

        /**
         * 设置是否自己发送
         *
         * @param isSelf 是否自己发送
         * @return {@link Builder}
         */
        public Builder setIsSelf(boolean isSelf) {
            code.isSelf = isSelf;
            return this;
        }

        /**
         * 设置前缀
         *
         * @param prefix 前缀
         * @return {@link Builder}
         */
        public Builder setPrefix(String prefix) {
            if (prefix != null) code.prefix = prefix;
            return this;
        }

        /**
         * 设置后缀
         *
         * @param suffix 后缀
         * @return {@link Builder}
         */
        public Builder setSuffix(String suffix) {
            if (suffix != null) code.suffix = suffix;
            return this;
        }
    }
}
