package example;
import java.util.*;

/**
 * Minimal file-sync client used as the article's running example.
 * The bug in the narrative: cancel() set a flag that the transfer loop only
 * checked between retries, so a pending transfer continued after
 * cancellation. The fix below clears the pending queue on cancel and checks
 * the flag before each chunk. (Illustrative fixture, not production code.)
 */
public final class SyncClient {
    private final Deque<String> pending = new ArrayDeque<>();
    private boolean cancelled = false;

    public void enqueue(String chunk) { pending.add(chunk); }

    public void cancel() {
        cancelled = true;
        pending.clear(); // the fix: pending work must not survive cancellation
    }

    /** Returns chunks actually transferred before completion/cancellation. */
    public List<String> transferAll() {
        List<String> done = new ArrayList<>();
        while (!pending.isEmpty()) {
            if (cancelled) break;
            done.add(pending.poll());
        }
        return done;
    }

    public int pendingCount() { return pending.size(); }
}
