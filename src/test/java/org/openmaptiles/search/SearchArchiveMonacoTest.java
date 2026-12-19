package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onthegomap.planetiler.TestUtils;
import com.onthegomap.planetiler.config.Arguments;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Builds Monaco's search archive twice, in one tile per layer and in many small ones (small shards, small word buckets,
 * short lists), and reads them as a client would by docs/search-format.md.
 */
class SearchArchiveMonacoTest {
  private static final long WORD_BYTES = 3_000;
  private static final int MOST = 40;
  @TempDir
  static Path tmpDir;
  private static TestArchive whole, parts, resplit;

  /** A cities500 file: Monaco's towns, and many made-up ones far off sharing names, to fill the word index. */
  static Path cities(Path dir) throws Exception {
    List<String> rows = new ArrayList<>();
    rows.add(row(2993458, "Monaco", "Monaco", "Monako,Μονακό", 43.73333, 7.41667, 32965, "MC", "00"));
    rows.add(row(2993457, "Monte-Carlo", "Monte-Carlo", "", 43.73976, 7.42732, 15200, "MC", "00"));
    rows.add(row(3034006, "Beausoleil", "Beausoleil", "Bausolei,Босолей", 43.74311, 7.42250, 12984, "FR", "93"));
    rows.add(row(3029030, "Cap-d'Ail", "Cap-d'Ail", "", 43.72186, 7.40429, 4565, "FR", "93"));
    for (int i = 0; i < 300; i++) {
      String name = i % 3 == 0 ? "Hedong" : "Town " + (i / 7);
      rows.add(row(10_000_000 + i, name, name, "", -40 + i * 0.01, 100 + i * 0.01, (i * 7919) % 100_000, "AU", "02"));
    }
    Path file = dir.resolve("cities500.txt");
    Files.write(file, rows, StandardCharsets.UTF_8);
    return file;
  }

  static Path admin1(Path dir) throws Exception {
    Path file = dir.resolve("admin1CodesASCII.txt");
    Files.writeString(file, "MC.00\tMonaco\tMonaco\t2993457\nFR.93\tProvence-Alpes-Côte d'Azur\t" +
      "Provence-Alpes-Cote d'Azur\t2985244\nAU.02\tNew South Wales\tNew South Wales\t2155400\n");
    return file;
  }

  private static String row(long id, String name, String ascii, String alternates, double lat, double lon, long pop,
    String country, String admin1) {
    return String.join("\t", Long.toString(id), name, ascii, alternates, Double.toString(lat), Double.toString(lon),
      "P", "PPL", country, "", admin1, "", "", "", Long.toString(pop), "", "", "Europe/Monaco", "2024-01-01");
  }

  @BeforeAll
  static void build() throws Exception {
    Path osm = TestUtils.extractPathToResource(tmpDir, "monaco-latest.osm.pbf");
    Path cities = cities(tmpDir), admin1 = admin1(tmpDir);
    // planned at a hundredth of its size, the word index is one bucket until it is written: every split a re-split
    Path out = tmpDir.resolve("resplit.pmtiles");
    SearchArchive.run(Arguments.of("osm_path", osm, "cities", cities, "admin1", admin1, "output", out, "tmpdir",
      tmpDir.resolve("tmp-resplit"), "word_bytes", WORD_BYTES, "word_most", MOST, "word_top", 20, "word_plan", 0.001));
    resplit = new TestArchive(Files.readAllBytes(out));
    for (var whole : List.of(true, false)) {
      out = tmpDir.resolve(whole ? "whole.pmtiles" : "parts.pmtiles");
      SearchArchive.run(Arguments.of("osm_path", osm, "cities", cities, "admin1", admin1, "output", out, "tmpdir",
        tmpDir.resolve("tmp-" + whole), "threads", 2, "shard_bytes", whole ? 10_000_000 : 400, "word_bytes",
        whole ? 10_000_000 : WORD_BYTES, "word_most", whole ? 2000 : MOST, "word_top", 20));
      assertFalse(Files.exists(tmpDir.resolve("tmp-" + whole)), "temp directory left behind");
      if (whole) {
        SearchArchiveMonacoTest.whole = new TestArchive(Files.readAllBytes(out));
      } else {
        parts = new TestArchive(Files.readAllBytes(out));
      }
    }
  }

  @Test
  void testEveryNumberEntryIsReferredToOnceAndEveryRefResolves() {
    for (TestArchive a : List.of(whole, parts)) {
      Map<Shards.NumberEntry, Integer> referred = new HashMap<>();
      for (var shard : a.numbers()) {
        shard.entries().forEach(n -> referred.put(n, 0));
      }
      assertFalse(referred.isEmpty());
      for (var shard : a.names()) {
        for (var e : shard.entries()) {
          long sum = 0;
          for (var ref : e.refs()) {
            var n = a.resolve(e.name(), ref, shard.labels());
            assertNotNull(n, e.name() + " " + ref);
            assertEquals(n.numbers().size(), ref.count(), e.name());
            referred.merge(n, 1, Integer::sum);
            sum += ref.count();
          }
          assertEquals(e.numbers(), sum, e.name());
        }
      }
      referred.forEach((n, times) -> assertEquals(1, times, n.name()));
    }
    assertTrue(parts.numbers().size() > 3, "the small shards should part Monaco's numbers");
    assertTrue(parts.names().size() > 3, "the small shards should part Monaco's names");
  }

  /** An entry as a client knows it across tiles: kind, nameKey, its towns (a street joined across towns has more). */
  record Id(int kind, String name, String towns) {}

  /** A name shard entry's id: its first label's town. */
  private static Id id(Shards.Entry e, List<Shards.Label> labels) {
    return new Id(e.kind(), Fold.nameKey(e.name()), Long.toString(e.labels().isEmpty() ? 0 :
      labels.get(e.labels().getFirst()).geonameId()));
  }

  /** A word bucket entry's id: all its labels' towns. */
  private static Id wordId(Shards.Entry e, List<Shards.Label> labels) {
    var towns = e.labels().stream().map(l -> labels.get(l).geonameId()).sorted().map(String::valueOf).toList();
    return new Id(e.kind(), Fold.nameKey(e.name()), towns.isEmpty() ? "0" : String.join(",", towns));
  }

  /**
   * The client's merge (docs/search-format.md, "Entries across shards"), to the addresses each merged entry reaches:
   * the same identity is one entry; then each ref of an address entry moves to the street, square or place of its name
   * and town, else to the nearest entry of its name with a point within 1 km of the ref's point.
   */
  private static Map<Id, List<String>> merged(TestArchive a) {
    Map<Id, Set<Shards.Point>> points = new HashMap<>();
    Map<Id, List<String>> addresses = new TreeMap<>(Comparator.comparing(Id::toString));
    record Ref(Id from, Shards.Point point, long town, List<String> numbers) {}
    List<Ref> refs = new ArrayList<>();
    for (var shard : a.names()) {
      for (var e : shard.entries()) {
        Id id = id(e, shard.labels());
        points.computeIfAbsent(id, k -> new HashSet<>()).addAll(e.points());
        addresses.computeIfAbsent(id, k -> new ArrayList<>());
        for (var r : e.refs()) {
          refs.add(new Ref(id, r.point(), shard.labels().get(r.label()).geonameId(), numbers(a, e.name(), r,
            shard.labels())));
        }
      }
    }
    for (Ref r : refs) {
      Id to = r.from();
      if (r.from().kind() == Shards.ADDRESS) {
        for (int kind : new int[]{Shards.PLACE, Shards.SQUARE, Shards.STREET}) {
          Id same = new Id(kind, r.from().name(), Long.toString(r.town()));
          to = points.containsKey(same) ? same : to;
        }
        if (to == r.from()) {
          double best = 1;
          for (var p : points.entrySet()) {
            if (p.getKey().kind() != Shards.ADDRESS && p.getKey().name().equals(r.from().name())) {
              for (var q : p.getValue()) {
                double km = SearchArchive.km(q.lon5(), q.lat5(), r.point().lon5(), r.point().lat5());
                if (km <= best) {
                  best = km;
                  to = p.getKey();
                }
              }
            }
          }
        }
      }
      addresses.get(to).addAll(r.numbers());
    }
    addresses.entrySet().removeIf(e -> e.getKey().kind() == Shards.ADDRESS && e.getValue().isEmpty());
    // rule 3: streets of one name with points within 500 m, chaining, are one entry of all their towns
    List<Id> streets = addresses.keySet().stream().filter(id -> id.kind() == Shards.STREET).toList();
    Map<Id, Id> parent = new HashMap<>();
    streets.forEach(id -> parent.put(id, id));
    java.util.function.UnaryOperator<Id> root = id -> {
      while (!parent.get(id).equals(id)) {
        id = parent.get(id);
      }
      return id;
    };
    for (Id s1 : streets) {
      for (Id s2 : streets) {
        if (s1.name().equals(s2.name()) && !root.apply(s1).equals(root.apply(s2)) && points.get(s1).stream().anyMatch(
          p -> points.get(s2).stream()
            .anyMatch(q -> SearchArchive.km(p.lon5(), p.lat5(), q.lon5(), q.lat5()) <= 0.5))) {
          parent.put(root.apply(s1), root.apply(s2));
        }
      }
    }
    Map<Id, List<Id>> joined = new HashMap<>();
    streets.forEach(id -> joined.computeIfAbsent(root.apply(id), k -> new ArrayList<>()).add(id));
    for (List<Id> street : joined.values()) {
      if (street.size() > 1) {
        List<String> numbers = new ArrayList<>();
        street.forEach(id -> numbers.addAll(addresses.remove(id)));
        var towns = street.stream().map(Id::towns).map(Long::parseLong).filter(t -> t != 0).distinct().sorted()
          .map(String::valueOf).toList();
        addresses.put(new Id(Shards.STREET, street.getFirst().name(), String.join(",", towns)), numbers);
      }
    }
    addresses.values().forEach(l -> l.sort(null));
    return addresses;
  }

  /** The house numbers a ref reaches, with their positions. */
  private static List<String> numbers(TestArchive a, String name, Shards.NumberRef r, List<Shards.Label> labels) {
    return a.resolve(name, r, labels).numbers().stream()
      .map(h -> h.number() + "@" + h.point().lon5() + "," + h.point().lat5()).toList();
  }

  @Test
  void testEntriesMergedAcrossShardsAreTheWholeOnes() {
    var fromWhole = merged(whole);
    var fromParts = merged(parts);
    assertTrue(fromWhole.values().stream().mapToInt(List::size).sum() > 100);
    assertEquals(fromWhole, fromParts);
  }

  /** The word index's entries, each once, with the house numbers its refs reach. */
  private static Map<Id, List<String>> wordEntries(TestArchive a, Map<Id, Shards.Entry> entries) {
    Map<Id, List<String>> out = new TreeMap<>(Comparator.comparing(Id::toString));
    for (int b = 0; b < a.bucketKeys().size(); b++) {
      var bucket = a.bucket(b);
      for (var e : bucket.entries()) {
        List<String> numbers = new ArrayList<>();
        e.refs().forEach(r -> numbers.addAll(numbers(a, e.name(), r, bucket.labels())));
        numbers.sort(null);
        Id id = wordId(e, bucket.labels());
        var before = out.put(id, numbers);
        assertTrue(before == null || before.equals(numbers), "an entry differs between buckets: " + id);
        entries.put(id, e);
      }
    }
    return out;
  }

  @Test
  void testWordIndexHoldsTheEntriesMergedOverAllShards() {
    Map<Id, Shards.Entry> entries = new HashMap<>();
    var words = wordEntries(whole, entries);
    var names = merged(whole);
    for (var w : words.entrySet()) {
      if (w.getKey().kind() <= Shards.ADDRESS) {
        assertEquals(names.get(w.getKey()), w.getValue(), w.getKey().toString());
      }
    }
    for (var n : names.entrySet()) {
      if (!n.getValue().isEmpty()) {
        assertEquals(n.getValue(), words.get(n.getKey()), n.getKey().toString());
      }
    }
    // each number entry is referred to by one ref in the word index
    long numbers = whole.numbers().stream().mapToLong(s -> s.entries().size()).sum();
    long refs = entries.values().stream().mapToLong(e -> e.refs().size()).sum();
    assertEquals(numbers, refs);
    Set<Integer> kinds = new HashSet<>();
    entries.keySet().forEach(id -> kinds.add(id.kind()));
    assertEquals(Set.of(Shards.STREET, Shards.SQUARE, Shards.PLACE, Shards.ADDRESS, Shards.TOWN, Shards.POI,
      Shards.POSTCODE), kinds);
    var monaco = entries.get(new Id(Shards.TOWN, "monaco", "2993458"));
    assertEquals(List.of("Monako", "Μονακό"), monaco.aliases());
    assertEquals(32965, monaco.population());
    // a town below 15,000 people is found by its own names only
    var beausoleil = entries.get(new Id(Shards.TOWN, "beausoleil", "3034006"));
    assertEquals(List.of(), beausoleil.aliases());
    // the small build's lists are cut, so it holds fewer; the same where it holds them
    var fromParts = wordEntries(parts, new HashMap<>());
    assertTrue(fromParts.size() > words.size() / 2);
    fromParts.forEach((id, n) -> assertEquals(words.get(id), n, id.toString()));
  }

  @Test
  void testEveryKeysEntriesAreInTheBucketItsLookupFinds() {
    for (TestArchive a : List.of(whole, parts, resplit)) {
      List<String> keys = a.bucketKeys();
      assertEquals(a.metadata().get("layers").get("words").get("buckets").asInt(), keys.size());
      assertEquals("", keys.getFirst());
      assertEquals(keys.stream().sorted().toList(), keys);
      for (String k : keys) {
        for (int i = 0; i < k.length(); i++) {
          assertTrue(keys.contains(k.substring(0, i)), "a prefix of " + k + " is no bucket key");
        }
      }
      Map<Integer, Set<Id>> held = new HashMap<>();
      Map<Integer, Set<String>> cut = new HashMap<>();
      Map<Id, Shards.Entry> entries = new HashMap<>();
      for (int b = 0; b < keys.size(); b++) {
        var bucket = a.bucket(b);
        assertEquals(b, bucket.index());
        Set<Id> ids = new HashSet<>();
        bucket.entries().forEach(e -> {
          ids.add(wordId(e, bucket.labels()));
          entries.putIfAbsent(wordId(e, bucket.labels()), e);
        });
        held.put(b, ids);
        cut.put(b, new HashSet<>(bucket.cut().stream().map(Shards.CutKey::key).toList()));
        bucket.cut().forEach(c -> assertTrue(c.total() > MOST));
      }
      int checked = 0;
      for (var e : entries.entrySet()) {
        for (String k : Fold.keys(e.getValue().name())) {
          int b = a.bucketOf(k);
          assertTrue(held.get(b).contains(e.getKey()) || cut.get(b).contains(k),
            e.getKey() + " not in the bucket of " + k + ", " + keys.get(b));
          checked++;
        }
      }
      assertTrue(checked > 1000, "keys checked " + checked);
    }
  }

  @Test
  void testWordBucketsAreSmallUnlessOneKeysListIs() {
    for (TestArchive a : List.of(parts, resplit)) {
      bucketsAreSmallUnlessOneKeysListIs(a);
    }
  }

  /**
   * In each bucket: an entry is there for a key of its name or of an alias the bucket kept, or for the bucket's top
   * (only a split bucket's, not the root's, at most {@code top} of them); an alias is kept for a key in this bucket or,
   * for a top entry, one that begins with the bucket key.
   */
  @Test
  void testTopsAndAliasesPerBucket() {
    for (TestArchive a : List.of(parts, resplit)) {
      List<String> keys = a.bucketKeys();
      int tops = 0;
      for (int b = 0; b < keys.size(); b++) {
        String bucketKey = keys.get(b);
        int index = b;
        boolean split = keys.stream().anyMatch(k -> k.length() > bucketKey.length() && k.startsWith(bucketKey));
        int topOnly = 0;
        for (var e : a.bucket(b).entries()) {
          boolean listed = Fold.keys(e.name()).stream().anyMatch(k -> a.bucketOf(k) == index);
          for (String alias : e.aliases()) {
            boolean here = Fold.keys(alias).stream().anyMatch(k -> a.bucketOf(k) == index);
            listed |= here;
            assertTrue(here || Fold.keys(alias).stream().anyMatch(k -> k.startsWith(bucketKey)),
              alias + " kept in " + bucketKey);
          }
          topOnly += listed ? 0 : 1;
        }
        assertTrue(topOnly == 0 || (split && !bucketKey.isEmpty() && topOnly <= 20), bucketKey + ": " + topOnly);
        tops += topOnly;
      }
      assertTrue(tops > 0, "no top entries");
    }
    var monako = whole.bucket(0).entries().stream().filter(e -> e.name().equals("Monaco") &&
      e.kind() == Shards.TOWN).findFirst().orElseThrow();
    assertEquals(List.of("Monako", "Μονακό"), monako.aliases());
  }

  private static void bucketsAreSmallUnlessOneKeysListIs(TestArchive parts) {
    List<String> keys = parts.bucketKeys();
    assertTrue(keys.size() > 10, "buckets " + keys.size());
    assertTrue(keys.stream().anyMatch(k -> k.length() >= 2), "no bucket split twice");
    for (int b = 0; b < keys.size(); b++) {
      if (parts.bucketBytes(b) > WORD_BYTES + 8) {
        // over only where no child of its key had keys to split off: every key it lists is its own key
        String key = keys.get(b);
        int index = b;
        var bucket = parts.bucket(b);
        for (var e : bucket.entries()) {
          for (String name : names(e)) {
            for (String k : Fold.keys(name)) {
              assertTrue(!k.startsWith(key) || parts.bucketOf(k) != index || k.equals(key),
                "bucket " + key + " is " + parts.bucketBytes(b) + " bytes with key " + k);
            }
          }
        }
      }
    }
  }

  private static List<String> names(Shards.Entry e) {
    List<String> out = new ArrayList<>(e.aliases());
    out.add(e.name());
    return out;
  }

  @Test
  void testMetadata() {
    var meta = whole.metadata();
    assertEquals(2, meta.get("imaginarium:search-format").asInt());
    assertEquals("{\"names\":{\"zoom\":14,\"shards\":1},\"numbers\":{\"zoom\":15,\"shards\":1},\"words\":{\"zoom\":9," +
      "\"buckets\":1,\"most\":2000,\"top\":20}}", meta.get("layers").toString());
    assertTrue(meta.get("attribution").asText().contains("GeoNames"));
  }
}
