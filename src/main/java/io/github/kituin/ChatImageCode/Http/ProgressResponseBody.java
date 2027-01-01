package io.github.kituin.ChatImageCode.Http;

import okhttp3.MediaType;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

import java.io.IOException;

/** Counts bytes without buffering or copying the entire response. A length of -1 is unknown. */
public class ProgressResponseBody extends ResponseBody {
    private final ResponseBody body;
    private final IProgressListener listener;
    private BufferedSource source;

    public ProgressResponseBody(ResponseBody body, IProgressListener listener) {
        this.body = body;
        this.listener = listener;
    }

    @Override
    public MediaType contentType() {
        return body.contentType();
    }

    @Override
    public long contentLength() {
        return body.contentLength();
    }

    @Override
    public BufferedSource source() {
        if (source == null) {
            source = Okio.buffer(new ForwardingSource(body.source()) {
                private long total;

                @Override
                public long read(Buffer sink, long byteCount) throws IOException {
                    long count = super.read(sink, byteCount);
                    if (count > 0) total += count;
                    listener.update(total, contentLength(), count == -1);
                    return count;
                }
            });
        }
        return source;
    }
}
