import java.util.List;

/**
 * Regression tests as a plain-Java runner (no JUnit dependency, so the
 * companion stays standard-library-only). In a Maven project the equivalent
 * selective run is:
 *   ./mvnw -Dtest=SyncClientTest#cancelStopsPendingTransfer test
 * The point the article makes: a green run that executed only
 * transfersQueuedChunks (1 test) is not evidence that
 * cancelStopsPendingTransfer (the regression test) passed.
 */
public final class SyncClientTest {
    static void transfersQueuedChunks() {
        SyncClient c = new SyncClient();
        c.enqueue("chunk-1");
        assertEquals(List.of("chunk-1"), c.transferAll());
    }

    static void cancelStopsPendingTransfer() {
        SyncClient c = new SyncClient();
        c.enqueue("chunk-1");
        c.enqueue("chunk-2");
        c.cancel();
        assertEquals(List.of(), c.transferAll());
        if (c.pendingCount() != 0) throw new AssertionError("pending not cleared on cancel");
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual))
            throw new AssertionError("expected " + expected + " but got " + actual);
    }

    public static void main(String[] args) {
        // Optional single-test selection, mirroring -Dtest=Class#method.
        String only = args.length > 0 ? args[0] : null;
        int run = 0, failed = 0;
        String[][] tests = {
            {"transfersQueuedChunks"},
            {"cancelStopsPendingTransfer"},
        };
        for (String[] t : tests) {
            if (only != null && !only.equals(t[0]) && !only.equals("SyncClientTest#" + t[0])) continue;
            run++;
            try {
                if (t[0].equals("transfersQueuedChunks")) transfersQueuedChunks();
                else cancelStopsPendingTransfer();
                System.out.println("PASS SyncClientTest#" + t[0]);
            } catch (AssertionError e) {
                failed++;
                System.out.println("FAIL SyncClientTest#" + t[0] + ": " + e.getMessage());
            }
        }
        // Surefire-style summary line, so the checkpoint collector's parser
        // exercises the same format a Maven run produces.
        System.out.printf("Tests run: %d, Failures: %d, Errors: 0, Skipped: 0%n", run, failed);
        if (run == 0) {
            System.err.println("unknown test selector: " + only);
            System.exit(2);
        }
        if (failed > 0) System.exit(1);
    }
}
