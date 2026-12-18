package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.carrotsearch.hppc.LongArrayList;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.reader.osm.OsmBlockSource;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** POIs from relations, through the relation members pass, on a few elements in memory. */
class SearchArchiveRelationTest {
  @TempDir
  Path tmpDir;

  private static OsmElement.Node node(long id, double lat, double lon) {
    return new OsmElement.Node(id, Map.of(), lat, lon);
  }

  private static OsmElement.Way way(long id, Map<String, Object> tags, long... nodes) {
    return new OsmElement.Way(id, tags, LongArrayList.from(nodes));
  }

  private static OsmElement.Relation.Member member(OsmElement.Type type, long ref, String role) {
    return new OsmElement.Relation.Member(type, ref, role);
  }

  @Test
  void testRelationPoisAtTheirLabelNodeOrTheMiddleOfTheirOuterWays() throws Exception {
    // a lake of two outer ways and an inner one, a park with a label node, a multipolygon with no wikidata
    List<OsmElement> nodes = List.of(node(1, 43.70, 7.40), node(2, 43.70, 7.50), node(3, 43.80, 7.50),
      node(4, 43.80, 7.40), node(5, 43.75, 7.45), node(6, 43.90, 7.60), node(7, 43.76, 7.44), node(8, 43.74, 7.43),
      node(9, 43.71, 7.41), node(10, 43.72, 7.41));
    List<OsmElement> ways = List.of(
      way(20, Map.of(), 1, 2, 3),
      way(21, Map.of(), 3, 4, 1),
      way(22, Map.of(), 7, 8, 9, 7),
      way(23, Map.of("highway", "residential", "name", "Rue du Lac"), 9, 10, 8));
    List<OsmElement> relations = List.of(
      new OsmElement.Relation(30, Map.of("type", "multipolygon", "natural", "water", "name", "Lac Test", "wikidata",
        "Q42"),
        List.of(member(OsmElement.Type.WAY, 20, "outer"), member(OsmElement.Type.WAY, 21, "outer"),
          member(OsmElement.Type.WAY, 22, "inner"))),
      new OsmElement.Relation(31, Map.of("type", "boundary", "boundary", "national_park", "name", "Parc Test",
        "wikidata", "Q43"),
        List.of(member(OsmElement.Type.WAY, 20, "outer"), member(OsmElement.Type.NODE, 6,
          "label"))),
      new OsmElement.Relation(32, Map.of("type", "multipolygon", "natural", "wood", "name", "Bois Test"),
        List.of(member(OsmElement.Type.WAY, 21, "outer"))),
      new OsmElement.Relation(33, Map.of("type", "boundary", "boundary", "administrative", "name", "Commune Test",
        "wikidata", "Q44"), List.of(member(OsmElement.Type.WAY, 21, "outer"))));
    OsmBlockSource source = next -> List.of(nodes, ways, relations).forEach(b -> next.accept(
      OsmBlockSource.Block.of(b)));
    Path qrank = tmpDir.resolve("qrank.csv.gz");
    var gz = new ByteArrayOutputStream();
    try (var out = new GZIPOutputStream(gz)) {
      out.write("Entity,QRank\nQ1,5\nQ42,10000\n".getBytes());
    }
    Files.write(qrank, gz.toByteArray());
    Path out = tmpDir.resolve("search.pmtiles");
    SearchArchive.run(Arguments.of("cities", SearchArchiveMonacoTest.cities(tmpDir), "admin1",
      SearchArchiveMonacoTest.admin1(tmpDir), "qrank", qrank, "output", out, "tmpdir", tmpDir.resolve("tmp")),
      "fixture", () -> source);
    TestArchive a = new TestArchive(Files.readAllBytes(out));
    Map<String, Shards.Entry> pois = new HashMap<>();
    for (int b = 0; b < a.bucketKeys().size(); b++) {
      a.bucket(b).entries().stream().filter(e -> e.kind() == Shards.POI).forEach(e -> pois.put(e.name(), e));
    }
    assertEquals(List.of("Lac Test", "Parc Test"), pois.keySet().stream().sorted().toList());
    // the lake: the middle of the box of its outer ways' first and middle nodes (1, 2; 3, 4)
    var lake = pois.get("Lac Test");
    assertEquals("water", lake.type());
    assertEquals(List.of(new Shards.Point(745_000, 4_375_000)), lake.points());
    // QRank 10,000: 10 log10(1 + 1,000) + 10
    assertEquals(40, lake.importance());
    var park = pois.get("Parc Test");
    assertEquals("national_park", park.type());
    assertEquals(List.of(new Shards.Point(760_000, 4_390_000)), park.points());
    assertTrue(park.importance() > 10, "a tenth of its town's population: " + park.importance());
  }
}
