package io.github.kituin.ChatImageCode;

/** Compatibility entry point for the loader's platform services. */
public class ChatImageCodeInstance {
    public static volatile IClientAdapter CLIENT_ADAPTER;
    public static volatile IServerAdapter SERVER_ADAPTER;
    public static volatile IChatImageCodeLogger LOGGER;

    public static ChatImageCode.Builder createBuilder() {
        return new ChatImageCode.Builder();
    }

    static void warn(String message, Throwable failure) {
        IChatImageCodeLogger logger = LOGGER;
        if (logger != null) logger.warn(message, failure);
    }
}
