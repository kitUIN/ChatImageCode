package io.github.kituin.ChatImageCode;

/** Optional syntaxes for a single scan. Explicit CICode tags are always recognized. */
public final class ParseOptions {
    public final boolean recognizeCq;
    public final boolean recognizeUris;

    public ParseOptions(boolean recognizeCq, boolean recognizeUris) {
        this.recognizeCq = recognizeCq;
        this.recognizeUris = recognizeUris;
    }
}
