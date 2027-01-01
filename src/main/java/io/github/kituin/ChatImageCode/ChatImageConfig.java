package io.github.kituin.ChatImageCode;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import java.io.File;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Public field names are also the on-disk keys used by existing clients. */
public class ChatImageConfig {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().setPrettyPrinting().create();
    public static final int DEFAULT_MAX_FILE_KIB = 10 * 1024;
    public static final double MIN_GIF_RATE = 0.1;
    public static final double MAX_GIF_RATE = 4.0;
    public static volatile File configFile;
    private static Path lastPath;
    private static ChatImageConfig lastGood;

    public String cachePath = "ChatImageCache";
    /** KiB. Local receive limit on clients, upload limit on servers. */
    public volatile int MaxFileSize = DEFAULT_MAX_FILE_KIB;
    public ServerCache serverCache = new ServerCache();

    public static final class ServerCache {
        public String directory = "ChatImageCache/server";
        public int maxFiles = 1000;
    }

    public int limitWidth = 125;
    public int limitHeight = 125;
    public int paddingLeft = 1;
    public int paddingRight = 1;
    public int paddingTop = 1;
    public int paddingBottom = 1;
    /** GIF and animated WebP playback multiplier. 1.0 keeps the encoded frame delays. */
    public double gifRate = 1.0;
    public boolean nsfw = false;
    public boolean cqCode = true;
    public boolean checkImageUri = true;
    public boolean dragImage = true;
    public boolean dragUseCicode = true;
    public boolean pasteImageUseCicode = true;
    public boolean autoUseFileName = false;
    public boolean experimentalTextComponentCompatibility = true;
    /** Network timeout in seconds. */
    public int timeout = 60;

    /** Soft texture budget. The only copy of a historical image is never evicted. */
    public int maxTextureMemoryMB = 128;
    /** Original encoded bytes retained for the lifetime of the chat session. */
    public int maxMemoryMB = 64;
    public boolean diskCacheEnabled = true;
    public int maxDiskCacheMB = 1024;

    private transient JsonObject original;

    public void save() {
        saveConfig(this);
    }

    /** Read a server snapshot without changing the client's adapter, path or active cache. */
    public static ChatImageConfig loadServerConfig(Path directory) {
        Path file = directory.resolve("chatimageconfig.json").toAbsolutePath().normalize();
        try {
            if (Files.notExists(file)) {
                ChatImageConfig defaults = new ChatImageConfig();
                JsonObject json = new JsonObject();
                json.addProperty("MaxFileSize", defaults.MaxFileSize);
                json.add("serverCache", GSON.toJsonTree(defaults.serverCache));
                write(file, json);
                return defaults;
            }
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                ChatImageConfig config = GSON.fromJson(reader, ChatImageConfig.class);
                if (config == null) throw new JsonParseException("Empty configuration");
                config.validateServer();
                return config;
            }
        } catch (IOException | JsonParseException | IllegalArgumentException | SecurityException failure) {
            ChatImageCodeInstance.warn("Invalid server configuration, attachment transfers disabled", failure);
            return null;
        }
    }

    /** Reload without rewriting the user's file. Failed reloads keep the last usable values. */
    public static synchronized ChatImageConfig loadConfig() {
        File file = configFile;
        if (file == null) return new ChatImageConfig();
        Path path = file.toPath().toAbsolutePath().normalize();
        if (Files.notExists(path)) {
            ChatImageConfig defaults = new ChatImageConfig();
            saveConfig(defaults);
            return defaults;
        }
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            JsonObject json = GSON.fromJson(reader, JsonObject.class);
            if (json == null) throw new JsonParseException("Empty configuration");
            ChatImageConfig config = GSON.fromJson(json, ChatImageConfig.class);
            if (!json.has("gifRate") && json.has("gifSpeed")) {
                // Old values measured waiting time. Keep the exact multiplier until the slider moves.
                Integer delay = GSON.fromJson(json.get("gifSpeed"), Integer.class);
                if (delay != null) {
                    if (delay < 0 || delay > 20) throw new IllegalArgumentException("Invalid legacy GIF delay");
                    config.gifRate = 4.0 / (delay + 1);
                }
            }
            config.validate();
            config.original = json;
            return remember(path, config);
        } catch (IOException | JsonParseException | IllegalArgumentException e) {
            ChatImageCodeInstance.warn("ChatImage configuration not loaded", e);
            if (path.equals(lastPath)) return lastGood;
            return remember(path, new ChatImageConfig());
        }
    }

    private static ChatImageConfig remember(Path path, ChatImageConfig config) {
        lastPath = path;
        lastGood = config;
        ClientStorage.configure(config);
        return config;
    }

    private void validateServer() {
        if (MaxFileSize <= 0 || serverCache == null || serverCache.directory == null ||
                serverCache.directory.trim().isEmpty() || serverCache.maxFiles <= 0 || serverCache.maxFiles > 32768) {
            throw new IllegalArgumentException("Invalid server cache or file limit");
        }
        new File(serverCache.directory).toPath();
    }

    private void validate() {
        validateServer();
        if (cachePath == null || cachePath.trim().isEmpty()) throw new IllegalArgumentException("Missing cache path");
        new File(cachePath).toPath();
        if (limitWidth <= 0 || limitHeight <= 0 || timeout <= 0 ||
                timeout > Integer.MAX_VALUE / 1000 || !Double.isFinite(gifRate) ||
                gifRate < MIN_GIF_RATE || gifRate > MAX_GIF_RATE ||
                maxTextureMemoryMB < 0 || maxMemoryMB < 0 || maxDiskCacheMB < 0) {
            throw new IllegalArgumentException("Invalid image, cache, playback or timeout limit");
        }
    }

    public static synchronized void saveConfig(ChatImageConfig config) {
        File file = configFile;
        if (config == null || file == null) return;
        try {
            config.validate();
            Path path = file.toPath().toAbsolutePath().normalize();
            JsonObject json = GSON.toJsonTree(config).getAsJsonObject();
            if (config.original != null) preserveExtensions(config.original, json);
            json.remove("gifSpeed");
            write(path, json);
            config.original = json;
            remember(path, config);
        } catch (IOException | IllegalArgumentException e) {
            ChatImageCodeInstance.warn("ChatImage configuration not saved", e);
        }
    }

    private static void preserveExtensions(JsonObject original, JsonObject updated) {
        original.entrySet().forEach(entry -> {
            JsonElement current = updated.get(entry.getKey());
            if (current == null) {
                updated.add(entry.getKey(), entry.getValue());
            } else if (current.isJsonObject() && entry.getValue().isJsonObject()) {
                preserveExtensions(entry.getValue().getAsJsonObject(), current.getAsJsonObject());
            }
        });
    }

    private static void write(Path path, JsonObject json) throws IOException {
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), "chatimage-", ".tmp");
        try {
            try (Writer writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                GSON.toJson(json, writer);
            }
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
