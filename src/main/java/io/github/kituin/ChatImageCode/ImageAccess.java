package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;
import io.github.kituin.ChatImageCode.protocol.V2;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Outgoing attachments never use a sender's absolute path as the network identifier. */
public final class ImageAccess {
    static final String EXTENSIONS = "(?:png|jpg|jpeg|jfif|gif|bmp|ico|webp)";
    private static final Pattern ATTACHMENT = Pattern.compile("ci://[a-f0-9]{32}\\." + EXTENSIONS);
    private static final Predicate<File> DENY = file -> false;
    private static volatile Predicate<File> localPolicy = DENY;

    private ImageAccess() {
    }

    /** Controls local preview only. Explicit outgoing selections have their own entry point. */
    public static void setLocalPolicy(Predicate<File> policy) {
        localPolicy = Objects.requireNonNull(policy, "policy");
    }

    public static void resetLocalPolicy() {
        localPolicy = DENY;
    }

    static boolean allowLocal(File file) {
        return localPolicy.test(file);
    }

    public static boolean isAttachment(String url) {
        return url != null && ATTACHMENT.matcher(url).matches();
    }

    public static String fileUri(Path path) {
        return path.toAbsolutePath().normalize().toUri().toASCIIString().replace(",", "%2C").replace("'", "%27");
    }

    public static boolean containsLocalUri(String message) {
        return DraftMessage.containsLocalUri(message);
    }

    /** Encode arguments already parsed by a loader's command dispatcher. A missing name uses the default. */
    public static String imageCommand(String url, String name) {
        return ImageCommand.publishable(url, name);
    }

    /** For clients without a command dispatcher. Only already publishable URLs may leave the client. */
    public static String expandImageCommand(String message) {
        return ImageCommand.expand(message);
    }

    public interface Stored {
        String ref();
        boolean valid();

        /** A server can confirm a fresh attachment without promising retention for a retry. */
        default boolean reusable() {
            return valid();
        }
    }

    /** All state belongs to one chat screen and is accessed only on the game thread. */
    public static final class Draft {
        private final Supplier<Object> session;
        private final BiFunction<Object, Path, CompletableFuture<? extends Stored>> upload;
        private final Consumer<ChatImageFrame.FrameError> failed;
        private final DraftSelections selections;
        private final Supplier<Object> playConnection;
        private String original;
        private Object submissionConnection;
        private Object uploadSession;
        private List<CompletableFuture<? extends Stored>> jobs;
        private boolean pending;
        private String replay;

        public Draft() {
            this(V2::session);
        }

        /** Supply the current Play connection, which can exist before the attachment channel is registered. */
        public Draft(Supplier<Object> playConnection) {
            this(playConnection, V2::session, V2::upload, error -> {
                IClientAdapter adapter = ChatImageCodeInstance.CLIENT_ADAPTER;
                if (adapter != null) adapter.uploadFailed(error);
            });
        }

        Draft(Supplier<Object> session, BiFunction<Object, Path, CompletableFuture<? extends Stored>> upload,
              Consumer<ChatImageFrame.FrameError> failed) {
            this(session, session, upload, failed);
        }

        Draft(Supplier<Object> playConnection, Supplier<Object> session,
              BiFunction<Object, Path, CompletableFuture<? extends Stored>> upload,
              Consumer<ChatImageFrame.FrameError> failed) {
            this.playConnection = Objects.requireNonNull(playConnection, "playConnection");
            this.selections = new DraftSelections(playConnection, failed);
            this.session = session;
            this.upload = upload;
            this.failed = failed;
        }

        /**
         * Prepare an entire drop or paste atomically. The field only sees opaque identifiers
         * of the same length as the eventual refs. No path enters the widget or chat history.
         * Return the existing selection on failure so vanilla paste leaves it intact.
         */
        public String select(String formatted, String field, String highlighted) {
            return select(formatted, field, highlighted, -1);
        }

        /** start is the left edge of the selection or the cursor position when nothing is selected. */
        public String select(String formatted, String field, String highlighted, int start) {
            return select(formatted, field, highlighted, start, false);
        }

        /** Only opt in for actual file selections, never for a temporary clipboard bitmap. */
        public String select(String formatted, String field, String highlighted, int start, boolean autoUseFileName) {
            return select(formatted, field, highlighted, start, autoUseFileName, null);
        }

        /** Keep the exact submitted tokens alive while the clipboard encoder or uploader still needs them. */
        public String select(String formatted, String field, String highlighted, int start, boolean autoUseFileName,
                             String encoding) {
            return selections.select(formatted, field, highlighted, start, autoUseFileName, pending ? original : encoding);
        }

        /** A temporary clipboard URI is unique to one paste. Rejected selections have no token for it. */
        public String selectedToken(String fileUri) {
            return selections.tokenFor(fileUri);
        }

        /**
         * Return true to suppress vanilla submission. Only explicit submissions can read files.
         * Leave the widget untouched until the signed send, including after errors or a retry.
         */
        public boolean intercept(String text, boolean explicit, Executor game, Consumer<String> send) {
            if (replay != null && replay.equals(text)) {
                replay = null;
                return false;
            }
            if (!containsLocalUri(text)) {
                ChatImageFrame.FrameError error = ImageCommand.error(text);
                if (error != null) {
                    if (explicit) {
                        cancel();
                        failed.accept(error);
                    }
                    return true;
                }
                if (explicit) discard();
                return false;
            }
            if (!explicit) return true;

            Object play = playConnection.get();
            Object current = session.get();
            if (submissionConnection != play || uploadSession != current || !text.equals(original)) cancel();
            if (pending) return true;
            if (play == null || current == null) {
                failed.accept(ChatImageFrame.FrameError.NO_ATTACHMENT_CHANNEL);
                return true;
            }

            final DraftMessage snapshot;
            try {
                snapshot = DraftMessage.parse(selections.expand(text, play));
                if (snapshot == null) {
                    failed.accept(ChatImageFrame.FrameError.DRAFT_TOO_LONG);
                    return true;
                }
            } catch (InvalidChatImageCodeException | IllegalArgumentException invalid) {
                failed.accept(ChatImageFrame.FrameError.INVALID_URL);
                return true;
            }

            List<CompletableFuture<? extends Stored>> batch = new ArrayList<>();
            for (int i = 0; i < snapshot.paths.size(); i++) {
                CompletableFuture<? extends Stored> previous = jobs == null ? null : jobs.get(i);
                boolean reuse = usable(previous) && previous.getNow(null).reusable();
                batch.add(reuse ? previous : upload.apply(current, snapshot.paths.get(i)));
            }
            submissionConnection = play;
            uploadSession = current;
            original = text;
            jobs = batch;
            pending = true;
            IClientAdapter adapter = ChatImageCodeInstance.CLIENT_ADAPTER;
            if (adapter != null) adapter.uploadStarted();
            CompletableFuture.allOf(batch.toArray(new CompletableFuture<?>[0]))
                    .whenCompleteAsync((unused, error) -> finish(batch, snapshot, error, send), game);
            return true;
        }

        private void finish(List<CompletableFuture<? extends Stored>> batch, DraftMessage snapshot,
                            Throwable error, Consumer<String> send) {
            if (batch != jobs) return; // cancelled, replaced or screen removed
            pending = false;
            if (submissionConnection != playConnection.get() || uploadSession != session.get()) {
                cancel();
                if (session.get() == null) failed.accept(ChatImageFrame.FrameError.NO_ATTACHMENT_CHANNEL);
                return;
            }
            if (error != null) {
                failed.accept(V2.failure(error));
                return;
            }
            List<String> references = new ArrayList<>(batch.size());
            for (CompletableFuture<? extends Stored> job : batch) {
                if (!usable(job)) {
                    failed.accept(ChatImageFrame.FrameError.SERVER_FILE_LOAD_ERROR);
                    return;
                }
                references.add(job.getNow(null).ref());
            }
            String ready = snapshot.render(references);
            if (containsLocalUri(ready)) {
                failed.accept(ChatImageFrame.FrameError.INVALID_URL);
                return;
            }
            ChatImageFrame.FrameError commandError = ImageCommand.error(ready);
            if (ready.length() > DraftMessage.MAX_MESSAGE || commandError != null) {
                failed.accept(commandError == null ? ChatImageFrame.FrameError.DRAFT_TOO_LONG : commandError);
                return;
            }
            cancel();
            replay = ready;
            try {
                send.accept(ready);
            } finally {
                replay = null;
            }
        }

        private static boolean usable(CompletableFuture<? extends Stored> job) {
            if (job == null || !job.isDone() || job.isCompletedExceptionally()) return false;
            Stored stored = job.getNow(null);
            return stored != null && stored.valid() && isAttachment(stored.ref());
        }

        /** Consume Escape only during an upload. Keep the screen and its editable field open. */
        public boolean cancelPending() {
            if (!pending) return false;
            cancel();
            IClientAdapter adapter = ChatImageCodeInstance.CLIENT_ADAPTER;
            if (adapter != null) adapter.uploadCancelled();
            return true;
        }

        public void cancel() {
            List<CompletableFuture<? extends Stored>> old = jobs;
            jobs = null;
            submissionConnection = null;
            uploadSession = null;
            original = null;
            pending = false;
            if (old != null) {
                for (CompletableFuture<?> job : old) job.cancel(false);
            }
        }

        public void discard() {
            cancel();
            selections.clear();
        }
    }

    static void loadAttachment(String url) {
        V2.request(url);
    }
}
