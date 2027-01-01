package io.github.kituin.ChatImageCode.protocol;

/** Token bucket in wire bytes, with at most a quarter second of burst credit. */
final class RateLimit {
    private final int rate;
    // Credit in thousandths of a byte avoids losing the fractional refill each tick.
    private long last, credit;

    RateLimit(int rate) {
        this.rate = rate;
        this.credit = rate * 250L;
    }

    private void refill(long now) {
        if (last != now) {
            credit = Math.min(rate * 250L, credit + Math.max(0, Math.min(1000, now - last)) * rate);
            last = now;
        }
    }

    boolean allows(long now, int bytes) {
        refill(now);
        return credit >= bytes * 1000L;
    }

    void debit(long now, int bytes) {
        // Control frames take priority, but still count even when sent after an idle period.
        refill(now);
        credit -= bytes * 1000L;
    }
}
