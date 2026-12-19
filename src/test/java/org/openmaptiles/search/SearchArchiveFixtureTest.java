package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.carrotsearch.hppc.LongArrayList;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.reader.osm.OsmBlockSource;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A few towns and elements in memory, built and read back: labels, regions, postcodes, places and towns. */
class SearchArchiveFixtureTest {
  @TempDir
  static Path tmpDir;
  private static TestArchive archive;
  private static final List<OsmElement> NODES = new ArrayList<>(), WAYS = new ArrayList<>();
  private static long nextId = 1;

  private static String town(long id, String name, String feature, String country, String admin1, double lat,
    double lon, long population) {
    return String.join("\t", Long.toString(id), name, name, "", Double.toString(lat), Double.toString(lon), "P",
      feature, country, "", admin1, "", "", "", Long.toString(population), "", "", "UTC", "2024-01-01");
  }

  private static long node(double lat, double lon, Map<String, Object> tags) {
    NODES.add(new OsmElement.Node(nextId, tags, lat, lon));
    return nextId++;
  }

  private static void street(String name, double lat, double lon) {
    long a = node(lat, lon, Map.of()), b = node(lat + 0.0002, lon + 0.0004, Map.of());
    WAYS.add(new OsmElement.Way(nextId++, Map.of("highway", "residential", "name", name), LongArrayList.from(a, b)));
  }

  private static void address(String street, String number, String postcode, String city, double lat, double lon) {
    Map<String, Object> tags = new HashMap<>(Map.of("addr:street", street, "addr:housenumber", number,
      "addr:postcode", postcode));
    if (city != null) {
      tags.put("addr:city", city);
    }
    node(lat, lon, tags);
  }

  @BeforeAll
  static void build() throws Exception {
    Path cities = tmpDir.resolve("cities500.txt"), admin1 = tmpDir.resolve("admin1CodesASCII.txt");
    Files.write(cities, List.of(
      town(1001, "Alpha", "PPL", "NO", "32", 60.0, 10.0, 50_000),
      town(1002, "Alpha Sentrum", "PPLX", "NO", "32", 60.0012, 10.0016, 0),
      town(1005, "Gamle Alpha", "PPLH", "NO", "32", 60.0011, 10.0013, 0),
      town(1006, "Øde Alpha", "PPLQ", "NO", "32", 60.0011, 10.0014, 0),
      town(1007, "Brente Alpha", "PPLW", "NO", "32", 60.0011, 10.0015, 0),
      town(1003, "Beta", "PPLA2", "SE", "22", 60.0, 12.0, 0),
      town(1004, "Portland", "PPL", "US", "ME", 43.66, -70.26, 66_000),
      town(1008, "Gamma", "PPL", "NO", "32", 60.0, 10.04, 20_000)));
    Files.writeString(admin1, "NO.32\tAkershus\tAkershus\t3162656\nUS.ME\tMaine\tMaine\t4971068\n");
    // a street with three addresses and an addr:city, a suburb beside it
    street("Storgata", 60.0010, 10.0010);
    for (int i = 1; i <= 3; i++) {
      address("Storgata", Integer.toString(i), "1000", "Bydelen", 60.0011, 10.0012 + i * 0.00001);
    }
    node(60.0013, 10.0016, Map.of("place", "suburb", "name", "Sentrumsbyen"));
    // postcode 1000 in Sweden too
    street("Bygata", 60.0010, 12.0010);
    address("Bygata", "5", "1000", null, 60.0011, 12.0012);
    // a town of Alpha's name 600 m off is the town; a village 22 km off is a place
    node(60.005, 10.005, Map.of("place", "town", "name", "Alpha"));
    node(60.2, 10.0, Map.of("place", "village", "name", "Alpha"));
    street("Congress Street", 43.66, -70.26);
    // one street from Alpha to Gamma, ways of 110 m, an address at each end; another Storgata 2 km off, in Gamma
    long last = node(60.01, 10.0, Map.of());
    for (int i = 1; i <= 20; i++) {
      long next = node(60.01, 10.0 + i * 0.002, Map.of());
      WAYS
        .add(new OsmElement.Way(nextId++, Map.of("highway", "secondary", "name", "Langveien"), LongArrayList.from(last,
          next)));
      last = next;
    }
    address("Langveien", "1", "1001", null, 60.0101, 10.002);
    address("Langveien", "99", "1001", null, 60.0101, 10.038);
    street("Storgata", 60.0010, 10.0390);
    address("Storgata", "7", "1001", null, 60.0011, 10.0392);
    OsmBlockSource source = next -> List.of(NODES, WAYS).forEach(b -> next.accept(OsmBlockSource.Block.of(b)));
    Path out = tmpDir.resolve("search.pmtiles");
    SearchArchive.run(Arguments.of("cities", cities, "admin1", admin1, "output", out, "tmpdir", tmpDir.resolve("tmp")),
      "fixture", () -> source);
    archive = new TestArchive(Files.readAllBytes(out));
  }

  private static Shards.Entry named(Shards.NameShard shard, String name, int kind) {
    return shard.entries().stream().filter(e -> e.name().equals(name) && e.kind() == kind).findFirst().orElse(null);
  }

  @Test
  void testLabelsTownCityAndSuburbButNoCitySection() {
    var shard = archive.names().getFirst();
    var storgata = named(shard, "Storgata", Shards.STREET);
    assertEquals(List.of("Alpha", "Bydelen", "Sentrumsbyen"),
      storgata.labels().stream().map(l -> shard.labels().get(l).text()).toList());
    var alpha = shard.labels().get(storgata.labels().getFirst());
    assertEquals(new Shards.Label("Alpha", 1001, "NO", new Shards.Region("Akershus", "", 3162656)), alpha);
    assertEquals(new Shards.Label("Bydelen", 0, "NO", null), shard.labels().get(storgata.labels().get(1)));
    // its addresses are in the number cell of its first point: the ref is at that point
    assertEquals(storgata.points().getFirst(), storgata.refs().getFirst().point());
    assertEquals(3, storgata.numbers());
  }

  @Test
  void testUsRegionAbbreviation() {
    var shard = archive.names().getFirst();
    var congress = named(shard, "Congress Street", Shards.STREET);
    assertEquals(new Shards.Region("Maine", "ME", 4971068),
      shard.labels().get(congress.labels().getFirst()).region());
  }

  @Test
  void testPlaceATownStandsFor() {
    var shard = archive.names().getFirst();
    var alpha = shard.entries().stream().filter(e -> e.name().equals("Alpha") && e.kind() == Shards.PLACE).toList();
    assertEquals(1, alpha.size());
    assertEquals("village", alpha.getFirst().type());
  }

  @Test
  void testPostcodesByCountryAndTownsWithTheirPopulation() {
    Map<String, List<Shards.Entry>> byName = new HashMap<>();
    Map<Shards.Entry, Shards.Label> town = new HashMap<>();
    var bucket = archive.bucket(0);
    for (var e : bucket.entries()) {
      byName.computeIfAbsent(e.name(), k -> new ArrayList<>()).add(e);
      town.put(e, bucket.labels().get(e.labels().getFirst()));
    }
    var postcodes = byName.get("1000");
    assertEquals(2, postcodes.size());
    assertEquals(List.of("NO", "SE"), postcodes.stream().map(e -> town.get(e).country()).sorted().toList());
    assertEquals(List.of(1L, 3L), postcodes.stream().map(Shards.Entry::numbers).sorted().toList());
    // a town cities500 gives no population has one by its feature code
    assertEquals(10_000, byName.get("Beta").getFirst().population());
    // a city section is an entry of its own, but labels nothing
    assertEquals(Shards.TOWN, byName.get("Alpha Sentrum").getFirst().kind());
    // nor do historical, abandoned and destroyed towns
    for (String notATown : List.of("Alpha Sentrum", "Gamle Alpha", "Øde Alpha", "Brente Alpha")) {
      assertEquals(Shards.TOWN, byName.get(notATown).getFirst().kind());
      assertFalse(bucket.entries().stream().anyMatch(e -> e.kind() != Shards.TOWN &&
        town.get(e).text().equals(notATown)), notATown);
    }
    assertNull(byName.get("Alpha").stream()
      .filter(e -> e.kind() == Shards.PLACE && e.points().getFirst().lat5() < 6_010_000).findFirst().orElse(null));
  }

  @Test
  void testAStreetAcrossTwoTownsIsOneEntryOfBothAndSeparateStreetsOfANameStayTwo() {
    var bucket = archive.bucket(0);
    var langveien = bucket.entries().stream().filter(e -> e.name().equals("Langveien")).toList();
    assertEquals(1, langveien.size());
    var street = langveien.getFirst();
    assertEquals(List.of("Alpha", "Gamma"), street.labels().stream().map(l -> bucket.labels().get(l).text()).sorted()
      .toList());
    assertEquals(2, street.refs().size());
    assertEquals(2, street.numbers());
    // the names layer keeps a part a town
    assertEquals(2, archive.names().stream().flatMap(n -> n.entries().stream())
      .filter(e -> e.name().equals("Langveien")).count());
    var storgata = bucket.entries().stream().filter(e -> e.name().equals("Storgata")).toList();
    assertEquals(List.of("Alpha", "Gamma"), storgata.stream().map(e -> bucket.labels().get(e.labels().getFirst())
      .text()).sorted().toList());
    storgata.forEach(e -> assertEquals(1, e.labels().size()));
  }
}
