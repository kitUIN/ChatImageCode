package io.github.kituin.ChatImageCode;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ConfigExtensionTest {
    @Test void saveUpdatesKnownKeysWithoutDroppingNestedExtensions(@TempDir Path folder) throws Exception {
        File previous = ChatImageConfig.configFile;
        Path file = folder.resolve("chatimageconfig.json");
        String input = "{\"gifSpeed\":3,\"custom\":true,\"serverCache\":{\"maxFiles\":8,"
                + "\"plugin\":{\"retain\":[2,4]},\"optional\":null}}";
        Files.write(file, input.getBytes(StandardCharsets.UTF_8));
        try {
            ChatImageConfig.configFile = file.toFile();
            ChatImageConfig config = ChatImageConfig.loadConfig();
            config.gifRate = 1.5;
            config.serverCache.maxFiles = 9;
            config.save();
            config.save();
            JsonObject saved = JsonParser.parseString(new String(Files.readAllBytes(file),
                    StandardCharsets.UTF_8)).getAsJsonObject();
            assertTrue(saved.get("custom").getAsBoolean());
            assertFalse(saved.has("gifSpeed"));
            assertEquals(1.5, saved.get("gifRate").getAsDouble());
            JsonObject cache = saved.getAsJsonObject("serverCache");
            assertEquals(9, cache.get("maxFiles").getAsInt());
            assertEquals("[2,4]", cache.getAsJsonObject("plugin").get("retain").toString());
            assertTrue(cache.get("optional").isJsonNull());
        } finally {
            ChatImageConfig.configFile = previous;
            ClientStorage.configure(new ChatImageConfig());
        }
    }
}
