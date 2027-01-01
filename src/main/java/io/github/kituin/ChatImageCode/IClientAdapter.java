package io.github.kituin.ChatImageCode;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Minecraft integration. Implementations own render-thread scheduling. */
public interface IClientAdapter {
    /** Network timeout in seconds. */
    int getTimeOut();

    <T> ChatImageFrame.TextureReader<T> loadTexture(InputStream image) throws IOException;

    /**
     * Override to upload pixels directly. The PNG fallback keeps existing
     * adapters binary compatible and avoids assumptions about pixel formats.
     */
    default <T> ChatImageFrame.TextureReader<T> loadTexture(BufferedImage image) throws IOException {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", png)) throw new IOException("No PNG encoder available");
        return loadTexture(new ByteArrayInputStream(png.toByteArray()));
    }

    /** Enable eviction only when the adapter can really free the underlying textures. */
    default boolean supportsTextureRelease() {
        return false;
    }

    /** Queue disposal after outstanding draws. Loaders should use their render executor. */
    default void scheduleTextureRelease(Runnable task) {
        task.run();
    }

    /** Destroy one registered texture. */
    default void releaseTexture(Object id) {
        // Old adapters retain their registered textures for the session.
    }

    /** Show a local translation on the game thread. Never pass the original draft or path. */
    default void uploadNotice(String translationKey) {
    }

    default void uploadStarted() {
        uploadNotice("upload_started.chatimage.message");
    }

    default void uploadCancelled() {
        uploadNotice("upload_cancelled.chatimage.message");
    }

    default void uploadFailed(ChatImageFrame.FrameError error) {
        uploadNotice(error.toTranslationKey());
    }

    void checkCachePath();

    /** Maximum encoded image size in KiB. */
    int getMaxFileSize();

    <T> T getProcessMessage(int process);
}
