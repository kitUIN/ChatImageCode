package io.github.kituin.ChatImageCode;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiFunction;
import java.util.function.Function;

import static io.github.kituin.ChatImageCode.ChatImageCodeInstance.CLIENT_ADAPTER;
import static io.github.kituin.ChatImageCode.ChatImageFrame.FrameError.LOADING_FROM_SERVER;

/** One texture, optionally followed by the remaining frames of an animation. */
public class ChatImageFrame<T> {
    private static final int DEFAULT_DELAY_MS = 100;

    private final IClientAdapter owner;
    private final List<ChatImageFrame<T>> siblings = new ArrayList<>();
    private final int delayMillis;
    private volatile T id;
    private int width;
    private int height;
    private int originalWidth;
    private int originalHeight;
    private FrameError error = FrameError.LOADING;
    private int index;
    private int butter;
    private boolean started;
    private long frameStartNanos;

    /** Takes ownership of a texture stream supplied by a legacy adapter. */
    public ChatImageFrame(InputStream image) {
        owner = CLIENT_ADAPTER;
        delayMillis = DEFAULT_DELAY_MS;
        try (InputStream input = image) {
            if (owner != null && input != null) {
                init(owner.loadTexture(input));
            } else {
                error = FrameError.FILE_LOAD_ERROR;
            }
        } catch (IOException e) {
            release();
            error = FrameError.FILE_LOAD_ERROR;
        }
    }

    public ChatImageFrame(BufferedImage image) {
        this(image, DEFAULT_DELAY_MS);
    }

    ChatImageFrame(BufferedImage image, int delayMillis) {
        owner = CLIENT_ADAPTER;
        this.delayMillis = delayMillis > 0 ? delayMillis : DEFAULT_DELAY_MS;
        if (owner == null || image == null) {
            error = FrameError.FILE_LOAD_ERROR;
            return;
        }
        try {
            init(owner.loadTexture(image));
        } catch (IOException e) {
            error = FrameError.FILE_LOAD_ERROR;
        }
    }

    private void init(TextureReader<T> texture) {
        if (texture == null || texture.getId() == null) {
            error = FrameError.ID_NOT_FOUND;
            return;
        }
        originalWidth = texture.getWidth();
        originalHeight = texture.getHeight();
        id = texture.getId();
        if (originalWidth <= 0 || originalHeight <= 0) {
            release();
            error = FrameError.FILE_LOAD_ERROR;
        }
    }

    public ChatImageFrame(FrameError error) {
        owner = null;
        delayMillis = DEFAULT_DELAY_MS;
        this.error = error;
    }

    public ChatImageFrame<T> append(ChatImageFrame<T> frame) {
        siblings.add(frame);
        return this;
    }

    /** Estimated texture storage, counting one RGBA copy of each frame. */
    public long estimatedBytes() {
        long bytes = id == null ? 0 : 4L * originalWidth * originalHeight;
        for (ChatImageFrame<T> frame : siblings) {
            bytes += frame.estimatedBytes();
        }
        return bytes;
    }

    void retire() {
        if (owner == null) release();
        else owner.scheduleTextureRelease(this::release);
    }

    /** Release through the adapter that registered each texture, even after a client change. */
    public void release() {
        T texture;
        synchronized (this) {
            texture = id;
            id = null;
        }
        if (texture != null) {
            try {
                owner.releaseTexture(texture);
            } catch (RuntimeException ex) {
                ChatImageCodeInstance.warn("Failed to release image texture", ex);
            }
        }
        for (ChatImageFrame<T> frame : siblings) {
            frame.release();
        }
    }

    public boolean checkLoad() {
        if (id == null) return false;
        for (ChatImageFrame<T> frame : siblings) {
            if (frame.id == null) return false;
        }
        return true;
    }

    private ChatImageFrame<T> currentFrame() {
        return index == 0 ? this : siblings.get(index - 1);
    }

    public boolean loadImage(int limitWidth, int limitHeight) {
        if (getId() == null) return false;
        limitSize(limitWidth, limitHeight);
        return true;
    }

    /** Scale down once using the original aspect ratio. Even a thin strip stays visible. */
    public void limitSize(int limitWidth, int limitHeight) {
        ChatImageFrame<T> current = currentFrame();
        int w = current.originalWidth;
        int h = current.originalHeight;
        if (w <= 0 || h <= 0) {
            width = height = 0;
            return;
        }
        int maxWidth = Math.max(1, Math.min(w, limitWidth));
        int maxHeight = Math.max(1, Math.min(h, limitHeight));
        if ((long) maxWidth * h <= (long) maxHeight * w) {
            width = maxWidth;
            height = Math.max(1, (int) ((long) maxWidth * h / w));
        } else {
            height = maxHeight;
            width = Math.max(1, (int) ((long) maxHeight * w / h));
        }
    }

    public FrameError getError() {
        return error;
    }

    public T getId() {
        return id == null ? null : currentFrame().id;
    }

    public int getHeight() {
        return height;
    }

    public List<ChatImageFrame<T>> getSiblings() {
        return siblings;
    }

    public int getWidth() {
        return width;
    }

    public int getOriginalHeight() {
        return originalHeight;
    }

    public int getOriginalWidth() {
        return originalWidth;
    }

    public int getIndex() {
        return index;
    }

    public void setIndex(int index) {
        this.index = Math.floorMod(index, siblings.size() + 1);
        started = false;
    }

    /** @deprecated Playback now follows the GIF clock instead of a render counter. */
    @Deprecated
    public int getButter() {
        return butter;
    }

    /** @deprecated Retained for existing adapters. This no longer changes playback timing. */
    @Deprecated
    public void setButter(int butter) {
        this.butter = butter;
    }

    /** Advance GIF and animated WebP playback. A rate of 2.0 halves each source delay. */
    public ChatImageFrame<T> gifLoop(double gifRate) {
        return gifLoop(gifRate, System.nanoTime());
    }

    ChatImageFrame<T> gifLoop(double gifRate, long nowNanos) {
        if (siblings.isEmpty()) return this;
        if (!started) {
            started = true;
            frameStartNanos = nowNanos;
            return this;
        }

        if (!Double.isFinite(gifRate)) gifRate = 1.0;
        double rate = Math.max(ChatImageConfig.MIN_GIF_RATE, Math.min(ChatImageConfig.MAX_GIF_RATE, gifRate));
        double nanosPerMillis = 1_000_000.0 / rate;
        long elapsed = nowNanos - frameStartNanos;
        long duration = Math.round(currentFrame().delayMillis * nanosPerMillis);
        if (elapsed < duration) return this;

        while (elapsed >= duration) {
            elapsed -= duration;
            index = (index + 1) % (siblings.size() + 1);
            if (index == 0) {
                // Skip whole loops after the user has been away from this tooltip.
                long cycle = Math.round(delayMillis * nanosPerMillis);
                for (ChatImageFrame<T> frame : siblings) cycle += Math.round(frame.delayMillis * nanosPerMillis);
                elapsed %= cycle;
            }
            duration = Math.round(currentFrame().delayMillis * nanosPerMillis);
        }
        frameStartNanos = nowNanos - elapsed;
        return this;
    }

    public <Mutable> Mutable getErrorMessage(Function<String, Mutable> newText,
                                             Function<String, Mutable> newTranslatableText,
                                             BiFunction<Mutable, Mutable, Mutable> appendText,
                                             ChatImageCode code) {
        switch (error) {
            case FILE_NOT_FOUND:
                if (!code.isSendFromSelf()) {
                    return newTranslatableText.apply(LOADING_FROM_SERVER.toTranslationKey());
                }
                return appendText.apply(newText.apply(code.getUrl()), newTranslatableText.apply(error.toTranslationKey()));
            case INVALID_IMAGE_URL:
            case INVALID_URL:
                return appendText.apply(newText.apply(code.getUrl()), newTranslatableText.apply(error.toTranslationKey()));
            case LOADING:
                Integer progress = ClientStorage.getProgress(code.getUrl());
                IClientAdapter adapter = CLIENT_ADAPTER;
                if (progress != null && adapter != null) return adapter.getProcessMessage(progress);
        }
        return newTranslatableText.apply(error.toTranslationKey());
    }

    public enum FrameError {
        /**
         * 找不到该文件
         */
        FILE_NOT_FOUND,
        /**
         * 找不到图片材质ID
         */
        ID_NOT_FOUND,
        /**
         * 文件加载错误
         */
        FILE_LOAD_ERROR,
        /**
         * 未知错误
         */
        OTHER_ERROR,
        /**
         * 加载中
         */
        LOADING,
        /**
         * 从服务器加载中
         */
        LOADING_FROM_SERVER,
        /**
         * 服务器加载图片失败
         */
        SERVER_FILE_LOAD_ERROR,
        /**
         * 无效的CICode格式
         */
        ILLEGAL_CICODE_ERROR,
        /**
         * 不受支持的图片格式
         */
        IMAGE_TYPE_NOT_SUPPORT,
        /**
         * 无效的图片链接
         */
        INVALID_IMAGE_URL,
        /**
         * 超时
         */
        TIMEOUT,
        /**
         * 无效的链接
         */
        INVALID_URL,
        /**
         * 图片过大
         */
        FILE_TOO_LARGE,
        DRAFT_TOO_LONG,
        NO_ATTACHMENT_CHANNEL,
        ATTACHMENT_UNAVAILABLE,
        ATTACHMENT_BUSY,
        UNSUPPORTED_CODEC,
        INTEGRITY_FAILED,
        STORAGE_ERROR,
        CACHE_FULL;

        /**
         * 快速转换为翻译键
         * @return "{小写name}.chatimage.exception"
         */
        public String toTranslationKey() {
            return name().toLowerCase(Locale.ROOT) + ".chatimage.exception";
        }
    }

    /**
     * 材质读取器,临时类
     * @param <T> 材质ID类
     */
    public static class TextureReader<T> {
        public T id;
        public int width;
        public int height;

        /**
         * 材质读取器,临时类
         * @param id 不同版本的材质ID
         * @param width 宽度
         * @param height 高度
         */
        public TextureReader(T id, int width, int height) {
            this.id = id;
            this.width = width;
            this.height = height;
        }

        public int getWidth() {
            return width;
        }

        public int getHeight() {
            return height;
        }

        public T getId() {
            return id;
        }
    }

}
