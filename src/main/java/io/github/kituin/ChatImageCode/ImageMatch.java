package io.github.kituin.ChatImageCode;

/** A validated image and its half-open UTF-16 interval in the original Java string. */
public final class ImageMatch {
    public enum Type { CICODE, CQ, URI }

    private final int start;
    private final int end;
    private final Type type;
    private final ChatImageDescriptor descriptor;

    ImageMatch(int start, int end, Type type, ChatImageDescriptor descriptor) {
        this.start = start;
        this.end = end;
        this.type = type;
        this.descriptor = descriptor;
    }

    public int getStart() {
        return start;
    }

    public int getEnd() {
        return end;
    }

    public Type getType() {
        return type;
    }

    public ChatImageDescriptor getDescriptor() {
        return descriptor;
    }
}
