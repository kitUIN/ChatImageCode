package io.github.kituin.ChatImageCode.protocol;

import io.github.kituin.ChatImageCode.protocol.Peer.Job;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static io.github.kituin.ChatImageCode.protocol.Frame.*;

/** Admission, per-direction slots and in-flight download deduplication for a single Play connection. */
final class TransferQueue {
    private static final int MAX_UPLOADS = 2, MAX_DOWNLOADS = 4, MAX_WAITING = 8;
    private final List<Job> pending = new ArrayList<>();
    private final Set<String> downloads = new HashSet<>();
    private int uploads, reads;
    private volatile int stopped;

    void stop(int reason) {
        stopped = reason;
    }

    int stopReason() {
        return stopped;
    }

    /** Zero means accepted or already downloading. Run failure callbacks after releasing the lock. */
    synchronized int offer(Job job) {
        if (stopped != 0) return stopped;
        if (job.ref != null && !downloads.add(job.ref)) return 0;
        // Only jobs of the matching direction can use an unoccupied slot.
        pending.removeIf(Job::cancelled);
        int puts = uploads + (job.source == null ? 0 : 1);
        int gets = reads + (job.source == null ? 1 : 0);
        for (Job queued : pending) {
            if (queued.source == null) gets++;
            else puts++;
        }
        if (Math.max(0, puts - MAX_UPLOADS) + Math.max(0, gets - MAX_DOWNLOADS) > MAX_WAITING) {
            downloads.remove(job.ref);
            return BUSY;
        }
        pending.add(job);
        return 0;
    }

    /** A remote request may start immediately, wait for a slot or fail with BUSY. */
    synchronized boolean admit(Frame frame, long now, boolean ready) {
        if (ready && reserveSlot(frame.type == PUT)) return true;
        if (pending.size() >= MAX_WAITING) throw new Invalid(BUSY);
        pending.add(new Job(frame, now));
        return false;
    }

    synchronized boolean removeRemote(UUID id) {
        return pending.removeIf(job -> job.remote.id.equals(id));
    }

    Job poll(long now) {
        return poll(now, true);
    }

    synchronized Job poll(long now, boolean ready) {
        Iterator<Job> it = pending.iterator();
        while (it.hasNext()) {
            Job job = it.next();
            if (job.cancelled()) {
                it.remove();
                continue;
            }
            if (job.queued < 0) job.queued = now;
            if (job.expired(now)) {
                // A waiting request never acquired a slot and will not reach release().
                it.remove();
                downloads.remove(job.ref);
                return job;
            }
            boolean upload = job.remote == null ? job.source != null : job.remote.type == PUT;
            if (ready && reserveSlot(upload)) {
                it.remove();
                return job;
            }
        }
        return null;
    }

    // Reserve before dropping the queue lock so concurrent submitters see the occupied slot.
    private boolean reserveSlot(boolean upload) {
        if (upload ? uploads >= MAX_UPLOADS : reads >= MAX_DOWNLOADS) return false;
        if (upload) uploads++;
        else reads++;
        return true;
    }

    synchronized void release(Frame request) {
        if (request.type == PUT) uploads--;
        else reads--;
        downloads.remove(request.ref);
    }

    synchronized List<Job> drain() {
        List<Job> jobs = new ArrayList<>(pending);
        pending.clear();
        downloads.clear();
        return jobs;
    }
}
