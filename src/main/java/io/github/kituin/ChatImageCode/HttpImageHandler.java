package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.ChatImageFrame.FrameError;
import io.github.kituin.ChatImageCode.Http.ProgressResponseBody;
import io.github.kituin.ChatImageCode.exception.FileTooLargeException;
import okhttp3.Call;
import okhttp3.Dispatcher;
import java.util.concurrent.Executors;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;

/** A single connection pool and one download per URL. All state transitions use the class monitor. */
public class HttpImageHandler {
    /** Legacy status view. Only active downloads are retained. */
    public static HashMap<String, Integer> HTTPS_MAP = new HashMap<>();
    private static final HashMap<String, Call> active = new HashMap<>();
    private static OkHttpClient client;
    private static int timeoutSeconds;

    public static synchronized boolean request(String url) {
        if (url == null) return false;
        if (active.containsKey(url)) return true;
        final Request request;
        try {
            request = new Request.Builder().url(url).header("User-Agent", "ChatImage").build();
        } catch (IllegalArgumentException invalid) {
            return false;
        }

        IClientAdapter adapter = ChatImageCodeInstance.CLIENT_ADAPTER;
        int timeout = adapter == null ? 60 : adapter.getTimeOut();
        if (timeout <= 0 || timeout > Integer.MAX_VALUE / 1000) timeout = 60;
        if (client == null || timeoutSeconds != timeout) {
            // The 26.x dispatcher mixin redirects this build() call inside request.
            OkHttpClient.Builder builder = client == null ? new OkHttpClient.Builder().dispatcher(dispatcher()) : client.newBuilder();
            client = builder.connectTimeout(timeout, TimeUnit.SECONDS)
                    .readTimeout(timeout, TimeUnit.SECONDS)
                    .callTimeout(timeout, TimeUnit.SECONDS).build();
            timeoutSeconds = timeout;
        }

        Call call = client.newCall(request);
        ImageCache cache = ClientStorage.cache();
        if (!cache.begin(url, false)) return true;
        active.put(url, call);
        HTTPS_MAP.put(url, 1);
        ClientStorage.setProgress(url, null);
        try {
            call.enqueue(new Download(url, cache, ImageLimits.maxBytes()));
        } catch (RuntimeException failure) {
            finish(url, call);
            cache.error(url, FrameError.FILE_LOAD_ERROR);
            throw failure;
        }
        return true;
    }

    private static Dispatcher dispatcher() {
        Dispatcher dispatcher = new Dispatcher(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "ChatImage download");
            thread.setDaemon(true);
            return thread;
        }));
        dispatcher.setMaxRequests(8);
        return dispatcher;
    }

    public static synchronized void cancelAll() {
        for (Call call : active.values()) call.cancel();
        for (String key : active.keySet()) {
            ClientStorage.setProgress(key, null);
            ClientStorage.cache().cancel(key);
        }
        active.clear();
        HTTPS_MAP.clear();
    }

    private static synchronized boolean finish(String url, Call call) {
        if (active.get(url) != call) return false;
        active.remove(url);
        HTTPS_MAP.remove(url);
        ClientStorage.setProgress(url, null);
        return true;
    }

    private static synchronized void update(String url, Call call, long count, long length) {
        if (length > 0 && active.get(url) == call) {
            ClientStorage.setProgress(url, (int) Math.min(100, 100.0 * count / length));
        }
    }

    private static final class Download implements Callback {
        private final String url;
        private final ImageCache cache;
        private final long limit;

        Download(String url, ImageCache cache, long limit) {
            this.url = url;
            this.cache = cache;
            this.limit = limit;
        }

        @Override
        public void onFailure(Call call, IOException failure) {
            if (finish(url, call)) cache.error(url, errorFor(failure));
        }

        @Override
        public void onResponse(Call call, Response response) {
            byte[] bytes = null;
            FrameError error = null;
            boolean current;
            try (Response owned = response) {
                ResponseBody body = owned.body();
                if (!owned.isSuccessful() || body == null) {
                    error = FrameError.INVALID_IMAGE_URL;
                } else {
                    if (body.contentLength() > limit) throw new FileTooLargeException();
                    ResponseBody progress = new ProgressResponseBody(body,
                            (count, length, done) -> update(url, call, count, length));
                    bytes = ImageLimits.read(progress.byteStream(), limit);
                }
            } catch (IOException failure) {
                error = errorFor(failure);
            } finally {
                // Remove the call before publishing an error so an immediate retry starts a new request.
                current = finish(url, call);
            }
            if (!current) return;
            if (error != null) cache.error(url, error);
            else cache.load(url, bytes);
        }

        private FrameError errorFor(IOException failure) {
            if (failure instanceof FileTooLargeException) return FrameError.FILE_TOO_LARGE;
            if (failure instanceof InterruptedIOException) return FrameError.TIMEOUT;
            return FrameError.FILE_LOAD_ERROR;
        }
    }
}
