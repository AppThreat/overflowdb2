package overflowdb;

import org.junit.Test;
import overflowdb.testdomains.gratefuldead.Artist;
import overflowdb.testdomains.gratefuldead.FollowedBy;
import overflowdb.testdomains.gratefuldead.GratefulDead;
import overflowdb.testdomains.gratefuldead.Song;
import overflowdb.testdomains.gratefuldead.SungBy;
import overflowdb.testdomains.gratefuldead.WrittenBy;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Sizing of the array that holds a node's edges: as it grows, when it is read from disk, and when it is trimmed. */
public class AdjacentNodesAllocationTest {

  @Test
  public void aFullBlockGrowsByHalfOfItsEdges() {
    try (Graph graph = GratefulDead.newGraph()) {
      Node song = graph.addNode(Song.label);
      Node artist = graph.addNode(Artist.label);
      assertCapacities(song, artist, SungBy.LABEL, 1);

      /* followedBy edges carry a property, so each takes two slots */
      Node other = graph.addNode(Song.label);
      assertCapacities(other, graph.addNode(Song.label), FollowedBy.LABEL, 2);
    }
  }

  private static void assertCapacities(Node from, Node to, String label, int stride) {
    int[] capacities = {1, 2, 3, 4, 6, 9, 13, 19, 28, 42};
    int step = 0;
    for (int edges = 1; edges <= 42; edges++) {
      from.addEdge(label, to);
      if (edges > capacities[step]) step++;
      assertEquals(capacities[step] * stride, arraySize(from));
    }
  }

  /* the degrees cross the points where the offsets widen from byte to short (128) and to int (32768) */
  @Test
  public void trimKeepsEdgesAtEveryOffsetWidth() {
    for (int degree : new int[] {0, 1, 2, 63, 64, 127, 128, 16_383, 16_384, 17_000}) {
      try (Graph graph = GratefulDead.newGraph()) {
        Node song = graph.addNode(Song.label);
        Node other = graph.addNode(Song.label);
        Node artist = graph.addNode(Artist.label);
        for (int i = 0; i < degree; i++) song.addEdge(FollowedBy.LABEL, other, FollowedBy.WEIGHT, i);
        song.addEdge(WrittenBy.LABEL, artist);
        NodeDb db = db(song);
        boolean dirty = db.isDirty();

        db.trim();

        assertEquals(dirty, db.isDirty());
        assertExactSize(db);
        assertWeights(range(0, degree), song);
        assertEquals(artist, song.out(WrittenBy.LABEL).next());
      }
    }
  }

  @Test
  public void aNodeReadFromDiskHasNoSpareSlotsAndCanStillBeChanged() throws IOException {
    for (int degree : new int[] {0, 1, 2, 3, 63, 64, 200, 17_000}) {
      File storage = File.createTempFile("overflowdb-test", "bin");
      storage.deleteOnExit();
      Config config = Config.withoutOverflow().withStorageLocation(storage.getAbsolutePath());
      long songId;
      long otherId;
      long artistId;
      try (Graph graph = GratefulDead.newGraph(config)) {
        Node song = graph.addNode(Song.label);
        Node other = graph.addNode(Song.label);
        Node artist = graph.addNode(Artist.label);
        for (int i = 0; i < degree; i++) song.addEdge(FollowedBy.LABEL, other, FollowedBy.WEIGHT, i);
        for (int i = 0; i < 3; i++) song.addEdge(WrittenBy.LABEL, artist);
        other.addEdge(FollowedBy.LABEL, song, FollowedBy.WEIGHT, -1);
        songId = song.id();
        otherId = other.id();
        artistId = artist.id();
      }

      try (Graph graph = GratefulDead.newGraph(config)) {
        Node song = graph.node(songId);
        Node other = graph.node(otherId);
        Node artist = graph.node(artistId);
        NodeDb db = db(song);
        assertFalse(db.isDirty());
        assertTrue(db.isPersistedAndClean());
        assertExactSize(db);
        assertWeights(range(0, degree), song);
        assertEquals(3, count(song.out(WrittenBy.LABEL)));
        assertEquals(0, count(song.out(SungBy.LABEL)));
        assertEquals(1, count(song.in(FollowedBy.LABEL)));

        /* insert into the first block (empty until now), a middle one and the last one */
        song.addEdge(SungBy.LABEL, artist);
        song.addEdge(WrittenBy.LABEL, artist);
        song.addEdge(FollowedBy.LABEL, other, FollowedBy.WEIGHT, degree);
        other.addEdge(FollowedBy.LABEL, song, FollowedBy.WEIGHT, -2);
        List<Integer> weights = range(0, degree + 1);
        assertWeights(weights, song);

        if (degree > 1) {
          Edge removed = song.outE(FollowedBy.LABEL).next();
          removed.remove();
          weights.remove(0);
        }
        song.outE(WrittenBy.LABEL).next().remove();
        db.trim();
        assertExactSize(db);
        assertTrue(db.isDirty());

        song.addEdge(FollowedBy.LABEL, other, FollowedBy.WEIGHT, degree + 1);
        weights.add(degree + 1);
        assertWeights(weights, song);
        assertEquals(1, count(song.out(SungBy.LABEL)));
        assertEquals(3, count(song.out(WrittenBy.LABEL)));
        assertEquals(2, count(song.in(FollowedBy.LABEL)));
      }
    }
  }

  @Test
  public void trimOfANodeWithoutEdgesLeavesAnEmptyArray() {
    try (Graph graph = GratefulDead.newGraph()) {
      Node song = graph.addNode(Song.label);
      assertEquals(0L, db(song).trim());
      assertEquals(0, arraySize(song));
      song.addEdge(FollowedBy.LABEL, song);
      assertEquals(1, count(song.out(FollowedBy.LABEL)));
      assertEquals(1, count(song.in(FollowedBy.LABEL)));
    }
  }

  private static NodeDb db(Node node) {
    return (NodeDb) ((NodeRef<?>) node).get();
  }

  private static int arraySize(Node node) {
    return db(node).getAdjacentNodes().nodesWithEdgeProperties.length;
  }

  private static void assertExactSize(NodeDb db) {
    AdjacentNodes adjacentNodes = db.getAdjacentNodes();
    int used = 0;
    for (int i = 0; 2 * i < adjacentNodes.offsetLengths(); i++) {
      used += db.blockLength(adjacentNodes, i);
    }
    assertEquals(used, adjacentNodes.nodesWithEdgeProperties.length);
  }

  private static List<Integer> range(int from, int until) {
    List<Integer> result = new ArrayList<>();
    for (int i = from; i < until; i++) result.add(i);
    return result;
  }

  private static void assertWeights(List<Integer> expected, Node song) {
    List<Object> actual = new ArrayList<>();
    song.outE(FollowedBy.LABEL).forEachRemaining(edge -> actual.add(edge.property(FollowedBy.WEIGHT)));
    assertEquals(expected, actual);
  }

  private static int count(java.util.Iterator<?> iterator) {
    int count = 0;
    while (iterator.hasNext()) {
      iterator.next();
      count++;
    }
    return count;
  }
}
