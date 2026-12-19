package org.openmaptiles.search;

import com.carrotsearch.hppc.LongArrayList;
import com.onthegomap.planetiler.reader.osm.OsmBlockSource;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * What search reads of an OpenStreetMap file, in three passes over it and no node map. Pass 1 keeps the nodes it wants
 * with their positions; for the ways it wants, the ids of the one or two nodes their position comes from (a street's
 * middle node; for an area, the middle of its first node and the node half way round, the centre of a rectangle); and
 * the relations that are POIs, with their label node or outer member ways. The relation members pass reads those ways'
 * first and middle nodes' ids (the file holds ways before relations); pass 2 reads the positions of every node wanted,
 * which the file holds before its ways.
 * <p>
 * Out of it: name records (streets, squares, places) keyed by their z(names) tile, address records keyed by their
 * z(numbers) tile, the POIs as word-index parts, and the suburbs and villages that label the entries around them.
 */
final class Extract {
  /** The highways that are streets, roads and paths, what someone would search a name of, the most important first. */
  static final List<String> STREETS = List.of("motorway", "trunk", "primary", "secondary", "tertiary", "unclassified",
    "residential", "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link", "living_street",
    "pedestrian", "service", "track", "road", "busway", "footway", "path", "cycleway", "bridleway", "steps");
  /**
   * The places that are entries themselves: those below town, and city and town (unless a cities500 town is it), the
   * most significant first.
   */
  static final List<String> PLACES = List.of("city", "town", "suburb", "village", "quarter", "neighbourhood", "hamlet",
    "isolated_dwelling", "locality");
  /** The places an entry is labelled with when it is the nearest. */
  static final Set<String> LABEL_PLACES = Set.of("suburb", "village");
  /** The tags a POI's type is the value of, the first present. */
  static final List<String> POI_TYPES = List.of("tourism", "historic", "natural", "leisure", "amenity", "railway",
    "aeroway", "man_made", "building", "boundary", "place");
  /** How far a cities500 town of a place's name stands for it. */
  static final double PLACE_TOWN_KM = 5;
  private static final List<String> ALIAS_KEYS = List.of("alt_name", "old_name", "short_name", "official_name",
    "int_name");
  private static final int TO_NAMES = 0, TO_NUMBERS = 1, TO_LABELS = 2, TO_POIS = 3;

  /** A suburb or village, by its name and position. */
  record LabelPlace(String name, int lon5, int lat5) {}

  /** A relation that is a POI: its payload, its label node (0 none) and its outer member ways. */
  private record RelationPoi(byte[] payload, long label, long[] ways) {}

  final KeySort names;
  final KeySort numbers;
  final KeySort parts;
  final Towns towns;
  final List<LabelPlace> labels = Collections.synchronizedList(new ArrayList<>());
  /** The Wikidata ids of the POIs, for their QRank. */
  final List<long[]> qids = Collections.synchronizedList(new ArrayList<>());
  private final List<RelationPoi> relations = Collections.synchronizedList(new ArrayList<>());
  final int nameZoom, numberZoom;
  final AtomicLong nodes = new AtomicLong(), ways = new AtomicLong(), relationCount = new AtomicLong(),
    missing = new AtomicLong(), placesTowns = new AtomicLong(), pois = new AtomicLong();

  Extract(KeySort names, KeySort numbers, KeySort parts, Towns towns, int nameZoom, int numberZoom) {
    this.names = names;
    this.numbers = numbers;
    this.parts = parts;
    this.towns = towns;
    this.nameZoom = nameZoom;
    this.numberZoom = numberZoom;
  }

  private static String tag(Map<String, Object> tags, String key) {
    Object v = tags.get(key);
    if (v == null) {
      return null;
    }
    String s = v.toString().strip();
    return s.isEmpty() ? null : s;
  }

  /**
   * How significant a type is among an entry's, smaller first: a street is the most important of its ways' highway
   * types, a place the most significant of its place types (a village merged with a locality of its name stays a
   * village).
   */
  static int significance(String type) {
    int i = STREETS.indexOf(type);
    i = i >= 0 ? i : PLACES.indexOf(type);
    return i >= 0 ? i : Integer.MAX_VALUE;
  }

  /** A name record's bytes but its position (which {@link SearchArchive.NameRecord} reads). */
  static byte[] nameRecord(int kind, String type, String name, List<String> aliases, int townPlusOne, long count,
    Map<String, Long> cities, long population, long qid) {
    Bytes.Out out = new Bytes.Out().u(kind).str(type).str(name).u(aliases.size());
    aliases.forEach(out::str);
    out.u(townPlusOne).u(count).u(cities.size());
    cities.forEach((city, n) -> out.str(city).u(n));
    return out.u(population).u(qid).bytes();
  }

  static byte[] withPoint(byte[] payload, int lon5, int lat5) {
    return new Bytes.Out().raw(payload, false).i32(lon5).i32(lat5).bytes();
  }

  /** An entry's other names: aliases, its English name, and a Latin spelling where the name is in another script. */
  static List<String> aliases(Map<String, Object> tags, String name) {
    Set<String> out = new LinkedHashSet<>();
    List<String> keys = new ArrayList<>(ALIAS_KEYS);
    keys.add("name:en");
    if (!isLatin(name)) {
      for (String k : tags.keySet()) {
        if (k.startsWith("name:") && (k.endsWith("-Latn") || k.equals("name:ja_rm"))) {
          keys.add(k);
        }
      }
    }
    for (String k : keys) {
      String v = tag(tags, k);
      if (v != null) {
        for (String part : v.split(";")) {
          String p = part.strip();
          if (!p.isEmpty() && !p.equals(name)) {
            out.add(p);
          }
        }
      }
    }
    return new ArrayList<>(out);
  }

  static boolean isLatin(String s) {
    return s.codePoints().filter(Character::isLetter)
      .allMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN);
  }

  /** The number of a {@code wikidata} tag ("Q243": 243), or 0. */
  static long qid(Map<String, Object> tags) {
    String v = tag(tags, "wikidata");
    if (v == null || v.length() < 2 || v.length() > 19 || v.charAt(0) != 'Q') {
      return 0;
    }
    for (int i = 1; i < v.length(); i++) {
      if (v.charAt(i) < '0' || v.charAt(i) > '9') {
        return 0;
      }
    }
    return Long.parseLong(v.substring(1));
  }

  /** A whole number, or 0. */
  static long wholeNumber(String v) {
    if (v == null || v.isEmpty() || v.length() > 12 || Shards.leadingDigits(v) != v.length()) {
      return 0;
    }
    return Long.parseLong(v);
  }

  /** A POI's payload, or null if the element is not one: it has a name, a wikidata id and a type. */
  private byte[] poi(Map<String, Object> tags, String name) {
    long qid = qid(tags);
    if (name == null || qid == 0) {
      return null;
    }
    for (String key : POI_TYPES) {
      String type = tag(tags, key);
      if (type != null) {
        qids.add(new long[]{qid});
        List<String> aliases = aliases(tags, name);
        Bytes.Out out = new Bytes.Out().str(type).str(name).u(aliases.size());
        aliases.forEach(out::str);
        return out.u(qid).bytes();
      }
    }
    return null;
  }

  /** What an element gives, as (target, payload without position) pairs; none if nothing. */
  List<Map.Entry<Integer, byte[]>> payloads(Map<String, Object> tags, boolean isWay) {
    List<Map.Entry<Integer, byte[]>> out = new ArrayList<>(2);
    String number = tag(tags, "addr:housenumber");
    if (number != null) {
      String street = tag(tags, "addr:street"), place = tag(tags, "addr:place"), city = tag(tags, "addr:city"),
        postcode = tag(tags, "addr:postcode");
      String filed = street != null ? street : place;
      if (filed != null || postcode != null) {
        out.add(Map.entry(TO_NUMBERS, new Bytes.Out().str(number).str(filed == null ? "" : filed)
          .str(city == null ? "" : city).str(postcode == null ? "" : postcode).bytes()));
      }
    }
    String name = tag(tags, "name");
    if (name == null) {
      return out;
    }
    String highway = tag(tags, "highway"), place = tag(tags, "place");
    boolean area = "yes".equals(tag(tags, "area"));
    int kind = -1;
    String type = null;
    if ("square".equals(place) || ("pedestrian".equals(highway) && area)) {
      kind = Shards.SQUARE;
      type = place != null ? place : highway;
    } else if (highway != null && isWay && !area && STREETS.contains(highway)) {
      kind = Shards.STREET;
      type = highway;
    } else if (place != null && PLACES.contains(place)) {
      kind = Shards.PLACE;
      type = place;
    }
    if (kind >= 0) {
      long population = kind == Shards.PLACE ? wholeNumber(tag(tags, "population")) : 0;
      out.add(Map.entry(TO_NAMES, nameRecord(kind, type, name, aliases(tags, name), 0, 0, Map.of(), population,
        qid(tags))));
    } else {
      byte[] poi = poi(tags, name);
      if (poi != null) {
        out.add(Map.entry(TO_POIS, poi));
      }
    }
    if (place != null && LABEL_PLACES.contains(place)) {
      out.add(Map.entry(TO_LABELS, new Bytes.Out().str(name).bytes()));
    }
    return out;
  }

  /** A relation's POI payload: a multipolygon, or a national park or protected area boundary, that is a POI. */
  private byte[] relationPoi(Map<String, Object> tags) {
    String type = tag(tags, "type"), boundary = tag(tags, "boundary"), place = tag(tags, "place");
    boolean wanted = "multipolygon".equals(type) ||
      ("boundary".equals(type) && ("national_park".equals(boundary) || "protected_area".equals(boundary)));
    return wanted && !PLACES.contains(place == null ? "" : place) && !"square".equals(place) ?
      poi(tags, tag(tags, "name")) : null;
  }

  private void emit(int target, byte[] payload, int lon5, int lat5) {
    switch (target) {
      case TO_NAMES -> {
        Bytes.In in = new Bytes.In(payload);
        if (in.ui() == Shards.PLACE) {
          in.str();
          if (towns.named(Fold.nameKey(in.str()), lon5, lat5, PLACE_TOWN_KM)) {
            // a cities500 town of its name stands for it
            placesTowns.incrementAndGet();
            return;
          }
        }
        names.add(Cells.tileIdAt(lon5, lat5, nameZoom), withPoint(payload, lon5, lat5));
      }
      case TO_NUMBERS -> numbers.add(Cells.tileIdAt(lon5, lat5, numberZoom), withPoint(payload, lon5, lat5));
      case TO_POIS -> {
        Bytes.In in = new Bytes.In(payload);
        WordIndex.Part p = new WordIndex.Part();
        p.kind = Shards.POI;
        p.type = in.str();
        p.name = in.str();
        for (int i = in.ui(); i > 0; i--) {
          p.aliases.add(in.str());
        }
        p.qid = in.u();
        p.town = towns.nearest(lon5, lat5);
        p.points.add(new Shards.Point(lon5, lat5));
        pois.incrementAndGet();
        WordIndex.add(parts, p);
      }
      default -> labels.add(new LabelPlace(new Bytes.In(payload).str(), lon5, lat5));
    }
  }

  private static int e5(double degrees) {
    return (int) Math.round(degrees * 1e5);
  }

  /** Work on one block's elements; returns false once past what the pass reads, to skip the blocks after. */
  private interface BlockWork {
    boolean run(Iterable<OsmElement> elements) throws IOException;
  }

  /** One pass over the file, blocks in parallel, until a block's work says it is past what it reads. */
  private static void pass(Supplier<OsmBlockSource> file, ExecutorService pool, int threads, BlockWork work) {
    Semaphore inFlight = new Semaphore(threads * 4);
    AtomicReference<Throwable> failed = new AtomicReference<>();
    AtomicBoolean past = new AtomicBoolean(false);
    try (var source = file.get()) {
      source.forEachBlock(block -> {
        if (past.get() || failed.get() != null) {
          return;
        }
        inFlight.acquireUninterruptibly();
        pool.submit(() -> {
          try {
            if (!work.run(block.decodeElements())) {
              past.set(true);
            }
          } catch (Throwable t) {
            failed.compareAndSet(null, t);
          } finally {
            inFlight.release();
          }
        });
      });
      inFlight.acquireUninterruptibly(threads * 4);
      inFlight.release(threads * 4);
    }
    if (failed.get() != null) {
      throw new IllegalStateException(failed.get());
    }
  }

  /** Runs the passes over {@code file} (opened afresh for each), keeping the ways' records in {@code tmp} meanwhile. */
  void run(Supplier<OsmBlockSource> file, Path tmp, int threads) throws Exception {
    Path wayFile = tmp.resolve("ways.bin");
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<long[]> idChunks = Collections.synchronizedList(new ArrayList<>());
    try {
      try (OutputStream wayOut = new BufferedOutputStream(Files.newOutputStream(wayFile), 1 << 20)) {
        pass(file, pool, threads, elements -> {
          pass1(elements, wayOut, idChunks);
          return true;
        });
      }
      long[][] memberNodes = membersPass(file, pool, threads, idChunks);
      long[] wanted = distinct(idChunks);
      int[] lon = new int[wanted.length], lat = new int[wanted.length];
      Arrays.fill(lon, Integer.MIN_VALUE);
      pass(file, pool, threads, elements -> pass2(elements, wanted, lon, lat));
      emitWays(wayFile, wanted, lon, lat);
      emitRelations(memberNodes, wanted, lon, lat);
    } finally {
      pool.shutdown();
      Files.deleteIfExists(wayFile);
    }
  }

  private void pass1(Iterable<OsmElement> elements, OutputStream wayOut, List<long[]> idChunks) throws IOException {
    Bytes.Out wb = new Bytes.Out();
    LongArrayList ids = new LongArrayList();
    for (OsmElement e : elements) {
      if (e instanceof OsmElement.Node n && !n.tags().isEmpty()) {
        for (var p : payloads(n.tags(), false)) {
          nodes.incrementAndGet();
          emit(p.getKey(), p.getValue(), e5(n.lon()), e5(n.lat()));
        }
      } else if (e instanceof OsmElement.Way w && !w.tags().isEmpty() && w.nodes().size() > 0) {
        LongArrayList refs = w.nodes();
        int n = refs.size();
        boolean closed = n > 3 && refs.get(0) == refs.get(n - 1);
        for (var p : payloads(w.tags(), true)) {
          ways.incrementAndGet();
          // a street's middle node; an area's first node and the one half way round
          boolean street = p.getKey() == TO_NAMES && p.getValue()[0] == Shards.STREET;
          long[] from = closed && !street ? new long[]{refs.get(0), refs.get((n - 1) / 2)} :
            new long[]{refs.get(n / 2)};
          wb.u(p.getKey()).u(from.length);
          for (long id : from) {
            wb.u(id);
            ids.add(id);
          }
          wb.raw(p.getValue(), true);
        }
      } else if (e instanceof OsmElement.Relation r && !r.tags().isEmpty()) {
        byte[] poi = relationPoi(r.tags());
        if (poi != null) {
          long label = 0;
          LongArrayList outer = new LongArrayList();
          for (var m : r.members()) {
            if (m.type() == OsmElement.Type.NODE && "label".equals(m.role())) {
              label = m.ref();
            } else if (m.type() == OsmElement.Type.WAY && (m.role() == null || m.role().isEmpty() ||
              "outer".equals(m.role()))) {
              outer.add(m.ref());
            }
          }
          if (label != 0) {
            ids.add(label);
          }
          relationCount.incrementAndGet();
          relations.add(new RelationPoi(poi, label, label != 0 ? new long[0] : outer.toArray()));
        }
      }
    }
    if (!ids.isEmpty()) {
      idChunks.add(ids.toArray());
    }
    if (wb.size() > 0) {
      byte[] bytes = wb.bytes();
      synchronized (wayOut) {
        wayOut.write(bytes);
      }
    }
  }

  /**
   * The relation members pass: for the outer ways of the relations with no label node, their first and middle nodes'
   * ids (added to those wanted). Returns the ways' ids, sorted, and their two nodes' ids.
   */
  private long[][] membersPass(Supplier<OsmBlockSource> file, ExecutorService pool, int threads,
    List<long[]> idChunks) {
    LongArrayList all = new LongArrayList();
    for (RelationPoi r : relations) {
      all.add(r.ways());
    }
    long[] wayIds = all.toArray();
    Arrays.sort(wayIds);
    int unique = 0;
    for (int i = 0; i < wayIds.length; i++) {
      if (i == 0 || wayIds[i] != wayIds[i - 1]) {
        wayIds[unique++] = wayIds[i];
      }
    }
    long[] ways = Arrays.copyOf(wayIds, unique), first = new long[unique], middle = new long[unique];
    if (unique > 0) {
      pass(file, pool, threads, elements -> {
        LongArrayList ids = new LongArrayList();
        boolean more = true;
        for (OsmElement e : elements) {
          if (e instanceof OsmElement.Relation) {
            more = false;
            break;
          }
          if (e instanceof OsmElement.Way w && w.nodes().size() > 0) {
            int i = Arrays.binarySearch(ways, w.id());
            if (i >= 0) {
              first[i] = w.nodes().get(0);
              middle[i] = w.nodes().get(w.nodes().size() / 2);
              ids.add(first[i], middle[i]);
            }
          }
        }
        if (!ids.isEmpty()) {
          idChunks.add(ids.toArray());
        }
        return more;
      });
    }
    return new long[][]{ways, first, middle};
  }

  /** The ids, sorted and distinct, in one array: sorted in place, so the planet's ~250 M ids are 2 GB once. */
  private static long[] distinct(List<long[]> idChunks) {
    long total = 0;
    for (long[] c : idChunks) {
      total += c.length;
    }
    long[] wanted = new long[Math.toIntExact(total)];
    int at = 0;
    for (int c = 0; c < idChunks.size(); c++) {
      System.arraycopy(idChunks.get(c), 0, wanted, at, idChunks.get(c).length);
      at += idChunks.get(c).length;
      idChunks.set(c, null);
    }
    idChunks.clear();
    Arrays.sort(wanted);
    int distinct = 0;
    for (int i = 0; i < wanted.length; i++) {
      if (i == 0 || wanted[i] != wanted[i - 1]) {
        wanted[distinct++] = wanted[i];
      }
    }
    return Arrays.copyOf(wanted, distinct);
  }

  /** Pass 2's work: the positions of the nodes wanted; false once past the file's nodes. */
  private static boolean pass2(Iterable<OsmElement> elements, long[] wanted, int[] lon, int[] lat) {
    // a block's nodes come in id order, so each search starts where the last one ended
    int from = 0;
    for (OsmElement e : elements) {
      if (!(e instanceof OsmElement.Node n)) {
        return false;
      }
      if (from > 0 && wanted[from - 1] >= n.id()) {
        from = 0;
      }
      int i = gallop(wanted, from, wanted.length, n.id());
      from = i >= 0 ? i + 1 : -i - 1;
      if (i >= 0) {
        lon[i] = e5(n.lon());
        lat[i] = e5(n.lat());
      }
    }
    return true;
  }

  /** The position of a node wanted, as {lon, lat}, or null if the file did not have it. */
  private static int[] position(long id, long[] wanted, int[] lon, int[] lat) {
    int i = Arrays.binarySearch(wanted, id);
    return i < 0 || lon[i] == Integer.MIN_VALUE ? null : new int[]{lon[i], lat[i]};
  }

  /** The ways, now with their positions. */
  private void emitWays(Path wayFile, long[] wanted, int[] lon, int[] lat) {
    try (InputStream in = new BufferedInputStream(Files.newInputStream(wayFile), 1 << 20)) {
      WayReader reader = new WayReader(in);
      while (reader.next()) {
        long sumLon = 0, sumLat = 0;
        boolean ok = true;
        for (long id : reader.ids) {
          int[] at = position(id, wanted, lon, lat);
          if (at == null) {
            ok = false;
            break;
          }
          sumLon += at[0];
          sumLat += at[1];
        }
        if (!ok) {
          missing.incrementAndGet();
          continue;
        }
        int k = reader.ids.length;
        emit(reader.target, reader.payload, (int) Math.round((double) sumLon / k),
          (int) Math.round((double) sumLat / k));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The relations' POIs: at their label node, else the middle of their outer ways' first and middle nodes' box. */
  private void emitRelations(long[][] memberNodes, long[] wanted, int[] lon, int[] lat) {
    for (RelationPoi r : relations) {
      int[] at = r.label() != 0 ? position(r.label(), wanted, lon, lat) : null;
      if (at == null) {
        int minLon = Integer.MAX_VALUE, minLat = Integer.MAX_VALUE, maxLon = Integer.MIN_VALUE,
          maxLat = Integer.MIN_VALUE;
        for (long way : r.ways()) {
          int i = Arrays.binarySearch(memberNodes[0], way);
          for (long node : i < 0 ? new long[0] : new long[]{memberNodes[1][i], memberNodes[2][i]}) {
            int[] p = position(node, wanted, lon, lat);
            if (p != null) {
              minLon = Math.min(minLon, p[0]);
              maxLon = Math.max(maxLon, p[0]);
              minLat = Math.min(minLat, p[1]);
              maxLat = Math.max(maxLat, p[1]);
            }
          }
        }
        at = minLon > maxLon ? null : new int[]{(int) (((long) minLon + maxLon) / 2), (int) (((long) minLat +
          maxLat) / 2)};
      }
      if (at == null) {
        missing.incrementAndGet();
      } else {
        emit(TO_POIS, r.payload(), at[0], at[1]);
      }
    }
    relations.clear();
  }

  /**
   * {@link Arrays#binarySearch(long[], int, int, long)} of {@code a[from..to)} for an id known to be above
   * {@code a[from - 1]}, looking 1, 2, 4 ... places on first: a node near the last one found costs a few compares.
   */
  static int gallop(long[] a, int from, int to, long id) {
    int lo = from, hi = from, step = 1;
    while (hi < to && a[hi] < id) {
      lo = hi + 1;
      hi = lo + step;
      step <<= 1;
    }
    return Arrays.binarySearch(a, lo, Math.min(hi + 1, to), id);
  }

  /** Reads the ways file back: target, node ids, payload, one after another. */
  private static final class WayReader {
    private final InputStream in;
    int target;
    long[] ids;
    byte[] payload;

    WayReader(InputStream in) {
      this.in = in;
    }

    private long u() throws IOException {
      long v = 0;
      for (int shift = 0;; shift += 7) {
        int x = in.read();
        if (x < 0) {
          throw new IOException("truncated");
        }
        v |= (long) (x & 0x7F) << shift;
        if ((x & 0x80) == 0) {
          return v;
        }
      }
    }

    boolean next() throws IOException {
      in.mark(1);
      if (in.read() < 0) {
        return false;
      }
      in.reset();
      target = (int) u();
      ids = new long[(int) u()];
      for (int i = 0; i < ids.length; i++) {
        ids[i] = u();
      }
      payload = in.readNBytes((int) u());
      return true;
    }
  }
}
