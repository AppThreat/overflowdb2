package overflowdb.storage;

import org.junit.Test;
import overflowdb.Config;
import overflowdb.Graph;
import overflowdb.Node;
import overflowdb.testdomains.simple.SimpleDomain;
import overflowdb.testdomains.simple.TestNode;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import static org.junit.Assert.*;

/** A batch that is lost, as when a serializer thread runs out of memory, neither hangs the writer nor loses nodes. */
public class NodesWriterLostBatchTest {

  @Test(timeout = 30_000)
  public void aResultThatWillNeverComeIsAFailure() {
    ForkJoinPool pool = new ForkJoinPool(1);
    try {
      NodesWriter.await(new CompletableFuture<>(), pool);
      fail("expected an exception");
    } catch (IllegalStateException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("not serialized"));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test(timeout = 30_000)
  public void aSlowResultIsWaitedFor() {
    ForkJoinPool pool = new ForkJoinPool(1);
    try {
      CompletableFuture<String> slow = CompletableFuture.supplyAsync(() -> {
        try {
          new CountDownLatch(1).await(2500, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return "done";
      }, pool);
      assertEquals("done", NodesWriter.await(slow, pool));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test(timeout = 60_000)
  public void nodesOfALostBatchAreWrittenByTheNextAttempt() throws Exception {
    final int count = 1000;
    final File file = File.createTempFile("lost-batch", ".odb");
    Files.delete(file.toPath());
    final AtomicBoolean outOfMemory = new AtomicBoolean(true);
    final Function<Object, Object> convert = value -> {
      if (value.equals("n500") && outOfMemory.getAndSet(false)) throw new OutOfMemoryError("test");
      return value;
    };
    try {
      final List<Long> ids = new ArrayList<>();
      try (Graph graph = SimpleDomain.newGraph(Config.withoutOverflow().withStorageLocation(file.getPath()))) {
        final List<Node> nodes = new ArrayList<>();
        for (int i = 0; i < count; i++) {
          final Node node = graph.addNode(TestNode.LABEL, TestNode.STRING_PROPERTY, "n" + i);
          nodes.add(node);
          ids.add(node.id());
        }
        final NodeSerializer serializer = new NodeSerializer(false, graph.getStorage(), convert);
        try {
          new NodesWriter(serializer, graph.getStorage()).writeAndClearBatched(nodes.spliterator(), count);
          fail("expected the first attempt to fail");
        } catch (CompletionException e) {
          assertTrue(e.toString(), e.getCause() instanceof OutOfMemoryError);
        }
      }
      try (Graph graph = SimpleDomain.newGraph(Config.withoutOverflow().withStorageLocation(file.getPath()))) {
        assertEquals(count, graph.nodeCount());
        for (int i = 0; i < count; i++) {
          assertEquals("n" + i, graph.node(ids.get(i)).property(TestNode.STRING_PROPERTY));
        }
      }
    } finally {
      Files.deleteIfExists(file.toPath());
    }
  }
}
