package example;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
class SyncClientTest {
  @Test void transfersQueuedChunks(){SyncClient c=new SyncClient();c.enqueue("chunk-1");assertEquals(List.of("chunk-1"),c.transferAll());}
  @Test void cancelStopsPendingTransfer(){SyncClient c=new SyncClient();c.enqueue("chunk-1");c.enqueue("chunk-2");c.cancel();assertEquals(List.of(),c.transferAll());assertEquals(0,c.pendingCount());}
}
