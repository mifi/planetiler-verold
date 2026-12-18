package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onthegomap.planetiler.TestUtils;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.pmtiles.Pmtiles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
 * Builds Monaco's search archive twice, in one shard per layer and in many small ones, and reads them as a client would
 * by docs/search-format.md.
 */
class SearchArchiveMonacoTest {
  private static final long BUCKET_BYTES = 3_000;
  @TempDir
  static Path tmpDir;
  private static Archive whole, parts;

  /** A cities500 file: Monaco's towns, and many made-up ones far off sharing keys, to fill several towns buckets. */
  private static Path cities() throws Exception {
    List<String> rows = new ArrayList<>();
    rows.add(row(2993458, "Monaco", "Monaco", "Monako,Μονακό", 43.73333, 7.41667, 32965));
    rows.add(row(2993457, "Monte-Carlo", "Monte-Carlo", "", 43.73976, 7.42732, 15200));
    rows.add(row(3034006, "Beausoleil", "Beausoleil", "", 43.74311, 7.42250, 12984));
    rows.add(row(3029030, "Cap-d'Ail", "Cap-d'Ail", "", 43.72186, 7.40429, 4565));
    for (int i = 0; i < 1500; i++) {
      String name = i % 3 == 0 ? "Hedong" : "Town " + (i / 7);
      rows.add(row(10_000_000 + i, name, name, "", -40 + i * 0.01, 100 + i * 0.01, (i * 7919) % 100_000));
    }
    Path file = tmpDir.resolve("cities500.txt");
    Files.write(file, rows, StandardCharsets.UTF_8);
    return file;
  }

  private static String row(long id, String name, String ascii, String alternates, double lat, double lon, long pop) {
    return String.join("\t", Long.toString(id), name, ascii, alternates, Double.toString(lat), Double.toString(lon),
      "P", "PPL", "MC", "", "00", "", "", "", Long.toString(pop), "", "", "Europe/Monaco", "2024-01-01");
  }

  @BeforeAll
  static void build() throws Exception {
    Path osm = TestUtils.extractPathToResource(tmpDir, "monaco-latest.osm.pbf");
    Path cities = cities();
    for (var whole : List.of(true, false)) {
      Path out = tmpDir.resolve(whole ? "whole.pmtiles" : "parts.pmtiles");
      SearchArchive.run(Arguments.of("osm_path", osm, "cities", cities, "output", out, "tmpdir",
        tmpDir.resolve("tmp-" + whole), "threads", 2, "shard_bytes", whole ? 10_000_000 : 1_500, "bucket_bytes",
        BUCKET_BYTES));
      assertFalse(Files.exists(tmpDir.resolve("tmp-" + whole)), "temp directory left behind");
      if (whole) {
        SearchArchiveMonacoTest.whole = new Archive(Files.readAllBytes(out));
      } else {
        parts = new Archive(Files.readAllBytes(out));
      }
    }
  }

  /** The archive's directory entries and their shards, gunzipped. */
  record Archive(Pmtiles.Header header, List<Pmtiles.Entry> entries, Map<Long, byte[]> shards) {
    Archive(byte[] file) {
      this(Pmtiles.Header.fromBytes(file), new ArrayList<>(), new HashMap<>());
      byte[] root = Arrays.copyOfRange(file, (int) header.rootDirOffset(),
        (int) (header.rootDirOffset() + header.rootDirLength()));
      for (Pmtiles.Entry e : Pmtiles.directoryFromBytes(Shards.gunzip(root))) {
        if (e.runLength() == 0) {
          int at = (int) (header.leafDirectoriesOffset() + e.offset());
          entries.addAll(Pmtiles.directoryFromBytes(Shards.gunzip(Arrays.copyOfRange(file, at, at + e.length()))));
        } else {
          entries.add(e);
        }
      }
      for (Pmtiles.Entry e : entries) {
        int at = (int) (header.tileDataOffset() + e.offset());
        shards.put(e.tileId(), Shards.gunzip(Arrays.copyOfRange(file, at, at + e.length())));
      }
    }

    /** What getZxy answers at a tile id: the entry at or before it, if its run reaches it. */
    byte[] at(long id) {
      Pmtiles.Entry found = null;
      for (Pmtiles.Entry e : entries) {
        if (e.tileId() <= id) {
          found = e;
        }
      }
      return found != null && id < found.tileId() + found.runLength() ? shards.get(found.tileId()) : null;
    }

    List<Shards.NameShard> names() {
      return entries.stream().filter(e -> e.tileId() >= Cells.base(14) && e.tileId() < Cells.base(15))
        .map(e -> Shards.decodeNames(shards.get(e.tileId()))).toList();
    }

    List<Shards.NumberShard> numbers() {
      return entries.stream().filter(e -> e.tileId() >= Cells.base(15))
        .map(e -> Shards.decodeNumbers(shards.get(e.tileId()))).toList();
    }

    List<Shards.TownBucket> towns() {
      List<Shards.TownBucket> out = new ArrayList<>();
      for (int i = 0; at(Cells.base(8) + i) != null; i++) {
        out.add(Shards.decodeTowns(at(Cells.base(8) + i)));
      }
      return out;
    }

    Shards.NumberShard numbersAt(Shards.Point p) {
      byte[] raw = at(Cells.tileIdAt(p.lon5(), p.lat5(), 15));
      return raw == null ? null : Shards.decodeNumbers(raw);
    }
  }

  /** The number entry a ref points to, or null. */
  private static Shards.NumberEntry resolve(Archive a, String name, Shards.NumberRef ref, Shards.NameShard shard) {
    var numbers = a.numbersAt(ref.point());
    if (numbers == null) {
      return null;
    }
    long town = shard.labels().get(ref.town()).geonameId();
    return numbers.entries().stream()
      .filter(n -> Fold.folded(n.name()).equals(Fold.folded(name)) && n.geonameId() == town).findFirst()
      .orElse(null);
  }

  @Test
  void testEveryNumberEntryIsReferredToOnceAndEveryRefResolves() {
    for (Archive a : List.of(whole, parts)) {
      Map<Shards.NumberEntry, Integer> referred = new HashMap<>();
      for (var shard : a.numbers()) {
        shard.entries().forEach(n -> referred.put(n, 0));
      }
      assertFalse(referred.isEmpty());
      for (var shard : a.names()) {
        for (var e : shard.entries()) {
          long sum = 0;
          for (var ref : e.numberRefs()) {
            var n = resolve(a, e.name(), ref, shard);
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

  @Test
  void testNoKeyIsSplitAcrossTownsBuckets() {
    List<Shards.TownBucket> buckets = parts.towns();
    assertTrue(buckets.size() > 3, "buckets " + buckets.size());
    Set<String> seen = new HashSet<>();
    String last = "";
    for (var b : buckets) {
      Set<String> keys = new HashSet<>();
      for (var k : b.keys()) {
        assertTrue(k.key().compareTo(last) >= 0, "keys sorted");
        last = k.key();
        keys.add(k.key());
      }
      for (String k : keys) {
        assertTrue(seen.add(k), "key in two buckets: " + k);
      }
      long gz = Shards.gzip(Shards.encode(b)).length;
      assertTrue(gz <= BUCKET_BYTES || keys.size() == 1, "bucket " + b.index() + " is " + gz + " bytes");
    }
    // the lookup the doc gives: the last bucket whose first key is at most the key holds all its towns
    var hedong = buckets.stream().filter(b -> b.keys().getFirst().key().compareTo("hedong") <= 0)
      .reduce((x, y) -> y).orElseThrow();
    assertEquals(500, hedong.keys().stream().filter(k -> k.key().equals("hedong")).count());
  }

  /** An entry as a client knows it across shards: kind, folded name, town. */
  record Id(int kind, String name, long town) {}

  /**
   * The client's merge (docs/search-format.md, "Entries across shards"), to the addresses each merged entry reaches:
   * the same identity is one entry; then each ref of an address entry moves to the street, square or place of its name
   * and town, else to the nearest entry of its name with a point within 1 km of the ref's point.
   */
  private static Map<Id, List<String>> merged(Archive a) {
    Map<Id, Set<Shards.Point>> points = new HashMap<>();
    Map<Id, List<String>> addresses = new TreeMap<>(java.util.Comparator.comparing(Id::toString));
    record Ref(Id from, Shards.Point point, long town, List<String> numbers) {}
    List<Ref> refs = new ArrayList<>();
    for (var shard : a.names()) {
      for (var e : shard.entries()) {
        long town = e.labels().isEmpty() ? 0 : shard.labels().get(e.labels().getFirst()).geonameId();
        Id id = new Id(e.kind(), Fold.folded(e.name()), town);
        points.computeIfAbsent(id, k -> new HashSet<>()).addAll(e.points());
        addresses.computeIfAbsent(id, k -> new ArrayList<>());
        for (var r : e.numberRefs()) {
          var n = resolve(a, e.name(), r, shard);
          refs.add(new Ref(id, r.point(), shard.labels().get(r.town()).geonameId(), n.numbers().stream()
            .map(h -> h.number() + "@" + h.point().lon5() + "," + h.point().lat5()).toList()));
        }
      }
    }
    for (Ref r : refs) {
      Id to = r.from();
      if (r.from().kind() == Shards.ADDRESS) {
        for (int kind : new int[]{Shards.PLACE, Shards.SQUARE, Shards.STREET}) {
          Id same = new Id(kind, r.from().name(), r.town());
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
    addresses.values().forEach(l -> l.sort(null));
    addresses.entrySet().removeIf(e -> e.getKey().kind() == Shards.ADDRESS && e.getValue().isEmpty());
    return addresses;
  }

  @Test
  void testEntriesMergedAcrossShardsAreTheWholeOnes() {
    var fromWhole = merged(whole);
    var fromParts = merged(parts);
    assertTrue(fromWhole.values().stream().mapToInt(List::size).sum() > 100);
    assertEquals(fromWhole, fromParts);
  }
}
