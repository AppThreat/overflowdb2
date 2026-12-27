package overflowdb.storage;

import org.junit.Test;
import org.msgpack.core.MessageBufferPacker;
import org.msgpack.core.MessageInsufficientBufferException;
import org.msgpack.core.MessagePack;
import overflowdb.Graph;
import overflowdb.NodeFactory;
import overflowdb.NodeRef;
import overflowdb.testdomains.simple.SimpleDomain;
import overflowdb.testdomains.simple.TestEdge;
import overflowdb.testdomains.simple.TestNode;
import overflowdb.testdomains.simple.TestNodeDb;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/** A thread reuses its unpacker from one record to the next; no record may see what another one left behind. */
public class NodeDeserializerTest {

  /* one, two, three and four byte UTF-8 sequences; the last is an emoji, a surrogate pair in Java */
  private static final String MIXED = "a\u00e9\u20ac\uD83D\uDE00";

  private static List<String> strings() {
    return Arrays.asList(
        "",
        "x".repeat(15),
        "x".repeat(16),
        "x".repeat(17),
        "x".repeat(15) + "\uD83D\uDE00",
        MIXED.repeat(50),
        "y".repeat(8191) + "\uD83D\uDE00",
        MIXED.repeat(20_000));
  }

  @Test
  public void roundTripsStringsOfAllSizes() throws IOException {
    try (Graph graph = SimpleDomain.newGraph()) {
      NodeSerializer serializer = new NodeSerializer(false, graph.getStorage());
      NodeDeserializer deserializer = newDeserializer(graph);
      for (String string : strings()) {
        TestNode node = (TestNode) graph.addNode(TestNode.LABEL,
            TestNode.STRING_PROPERTY, string,
            TestNode.STRING_LIST_PROPERTY, Arrays.asList(string, string + "z"));

        TestNodeDb read = (TestNodeDb) deserializer.deserialize(serializer.serialize(node.get()));

        assertEquals(string, read.stringProperty());
        assertEquals(Arrays.asList(string, string + "z"), read.stringListProperty());
      }
    }
  }

  @Test
  public void replacesMalformedUtf8() throws IOException {
    try (Graph graph = SimpleDomain.newGraph()) {
      byte[] bytes = serializedNode(graph, "x".repeat(40));
      int start = new String(bytes, StandardCharsets.ISO_8859_1).indexOf("xxxx");
      bytes[start + 3] = (byte) 0xff;
      bytes[start + 39] = (byte) 0xc3; // sequence cut off by the end of the string

      TestNodeDb read = (TestNodeDb) newDeserializer(graph).deserialize(bytes);

      assertEquals(new String(bytes, start, 40, StandardCharsets.UTF_8), read.stringProperty());
    }
  }

  @Test
  public void aFailedReadDoesNotAffectTheNextOne() throws IOException {
    try (Graph graph = SimpleDomain.newGraph()) {
      NodeDeserializer deserializer = newDeserializer(graph);
      byte[] bytes = serializedNode(graph, MIXED.repeat(20));
      for (int length = 0; length < bytes.length; length++) {
        byte[] truncated = Arrays.copyOf(bytes, length);
        assertThrows(MessageInsufficientBufferException.class, () -> deserializer.deserialize(truncated));
        assertThrows(MessageInsufficientBufferException.class, () -> deserializer.deserialize(truncated));

        TestNodeDb read = (TestNodeDb) deserializer.deserialize(bytes);
        assertEquals(MIXED.repeat(20), read.stringProperty());
      }
    }
  }

  @Test
  public void aNodeFactoryMayReadAnotherRecord() throws IOException {
    try (Graph graph = SimpleDomain.newGraph()) {
      byte[] outer = serializedNode(graph, "outer");
      byte[] inner = serializedNode(graph, "inner".repeat(100));
      NodeDeserializer plain = newDeserializer(graph);
      plain.deserialize(outer); // leaves an idle unpacker behind for the next read to take
      List<String> innerReads = new ArrayList<>();
      NodeFactory<TestNodeDb> readingFactory = new NodeFactory<TestNodeDb>() {
        @Override
        public String forLabel() {
          return TestNode.LABEL;
        }

        @Override
        public TestNodeDb createNode(NodeRef<TestNodeDb> ref) {
          try {
            innerReads.add(((TestNodeDb) plain.deserialize(inner)).stringProperty());
            assertEquals(TestNode.LABEL, plain.deserializeRef(inner).label());
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
          return TestNode.factory.createNode(ref);
        }

        @Override
        public NodeRef<TestNodeDb> createNodeRef(Graph graph, long id) {
          return TestNode.factory.createNodeRef(graph, id);
        }
      };

      TestNodeDb read = (TestNodeDb) newDeserializer(graph, readingFactory).deserialize(outer);

      assertEquals("outer", read.stringProperty());
      assertEquals(Arrays.asList("inner".repeat(100)), innerReads);
    }
  }

  @Test
  public void threadsReadWithTheirOwnUnpackers() throws Exception {
    try (Graph graph = SimpleDomain.newGraph()) {
      NodeDeserializer deserializer = newDeserializer(graph);
      List<byte[]> records = new ArrayList<>();
      for (String string : strings()) records.add(serializedNode(graph, string));
      ExecutorService executor = Executors.newFixedThreadPool(4);
      try {
        List<Future<?>> results = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
          int index = i % records.size();
          results.add(executor.submit(() -> {
            TestNodeDb read = (TestNodeDb) deserializer.deserialize(records.get(index));
            assertEquals(strings().get(index), read.stringProperty());
            return null;
          }));
        }
        for (Future<?> result : results) result.get();
      } finally {
        executor.shutdown();
      }
    }
  }

  @Test
  public void readsPropertyBytesUnchanged() throws IOException {
    try (Graph graph = SimpleDomain.newGraph()) {
      NodeSerializer serializer = new NodeSerializer(false, graph.getStorage());
      TestNode node = (TestNode) graph.addNode(TestNode.LABEL, TestNode.STRING_PROPERTY, MIXED.repeat(10));
      byte[] bytes = serializer.serialize(node.get());

      TestNodeDb read = (TestNodeDb) newDeserializer(graph).deserialize(bytes);

      assertArrayEquals(bytes, serializer.serialize(read));
    }
  }

  @Test
  public void aCorruptEdgeCountFailsWithoutReservingRoomForIt() throws IOException {
    try (Graph graph = SimpleDomain.newGraph()) {
      int nodeLabel = graph.getStorage().lookupOrCreateStringToIntMapping(TestNode.LABEL);
      int edgeLabel = graph.getStorage().lookupOrCreateStringToIntMapping(TestEdge.LABEL);
      byte[] bytes;
      try (MessageBufferPacker packer = MessagePack.newDefaultBufferPacker()) {
        packer.packLong(1).packInt(nodeLabel).packMapHeader(0);
        packer.packInt(1).packInt(edgeLabel).packInt(Integer.MAX_VALUE);
        bytes = packer.toByteArray();
      }
      assertThrows(MessageInsufficientBufferException.class, () -> newDeserializer(graph).deserialize(bytes));
    }
  }

  private static byte[] serializedNode(Graph graph, String string) throws IOException {
    TestNode node = (TestNode) graph.addNode(TestNode.LABEL, TestNode.STRING_PROPERTY, string);
    return new NodeSerializer(false, graph.getStorage()).serialize(node.get());
  }

  private NodeDeserializer newDeserializer(Graph graph) {
    return newDeserializer(graph, TestNode.factory);
  }

  private NodeDeserializer newDeserializer(Graph graph, NodeFactory<?> factory) {
    Map<String, NodeFactory<?>> factories = new HashMap<>();
    factories.put(TestNode.LABEL, factory);
    return new NodeDeserializer(graph, factories, false, graph.getStorage());
  }
}
