package org.openmaptiles.search;

import com.carrotsearch.hppc.LongArrayList;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmInputFile;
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

/**
 * What search reads of an OpenStreetMap file, in two passes over it and no node map. Pass 1 keeps the nodes it wants
 * with their positions, and for the ways it wants, the ids of the one or two nodes their position comes from (a
 * street's middle node; for an area, the middle of its first node and the node half way round, the centre of a
 * rectangle); pass 2 reads the positions of just those nodes, which the file holds before its ways. Relations are left
 * out.
 * <p>
 * Out of it: name records (streets, squares, places below town) keyed by their z(names) tile, address records keyed by
 * their z(numbers) tile, and the suburbs and villages that label the streets around them.
 */
final class Extract {
  /** The highways that are streets, roads and paths, what someone would search a name of, the most important first. */
  static final List<String> STREETS = List.of("motorway", "trunk", "primary", "secondary", "tertiary", "unclassified",
    "residential", "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link", "living_street",
    "pedestrian", "service", "track", "road", "busway", "footway", "path", "cycleway", "bridleway", "steps");
  /** The places below town that are entries themselves. */
  static final Set<String> PLACES = Set.of("suburb", "quarter", "neighbourhood", "village", "hamlet", "locality",
    "isolated_dwelling");
  /** The places a street is labelled with when it is the nearest. */
  static final Set<String> LABEL_PLACES = Set.of("suburb", "village");
  private static final List<String> ALIAS_KEYS = List.of("alt_name", "old_name", "short_name", "official_name",
    "int_name");
  private static final int TO_NAMES = 0, TO_NUMBERS = 1, TO_LABELS = 2;

  /** A suburb or village, by its name and position. */
  record LabelPlace(String name, int lon5, int lat5) {}

  final KeySort names;
  final KeySort numbers;
  final List<LabelPlace> labels = Collections.synchronizedList(new ArrayList<>());
  final int nameZoom, numberZoom;
  final AtomicLong nodes = new AtomicLong(), ways = new AtomicLong(), missing = new AtomicLong();

  Extract(KeySort names, KeySort numbers, int nameZoom, int numberZoom) {
    this.names = names;
    this.numbers = numbers;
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

  /** A name record's bytes but its position (which {@link Build.NameRecord} reads). */
  static byte[] nameRecord(int kind, String type, String name, List<String> aliases, int townPlusOne, long count,
    Map<String, Long> cities) {
    Bytes.Out out = new Bytes.Out().u(kind).str(type).str(name).u(aliases.size());
    aliases.forEach(out::str);
    out.u(townPlusOne).u(count).u(cities.size());
    cities.forEach((city, n) -> out.str(city).u(n));
    return out.bytes();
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

  /** What an element gives, as (target, payload without position) pairs; none if nothing. */
  static List<Map.Entry<Integer, byte[]>> payloads(Map<String, Object> tags, boolean isWay) {
    List<Map.Entry<Integer, byte[]>> out = new ArrayList<>(2);
    String number = tag(tags, "addr:housenumber");
    if (number != null) {
      String street = tag(tags, "addr:street"), place = tag(tags, "addr:place"), city = tag(tags, "addr:city");
      String filed = street != null ? street : place;
      if (filed != null) {
        out.add(Map.entry(TO_NUMBERS, new Bytes.Out().str(number).str(filed).str(city == null ? "" : city).bytes()));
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
      out.add(Map.entry(TO_NAMES, nameRecord(kind, type, name, aliases(tags, name), 0, 0, Map.of())));
    }
    if (place != null && LABEL_PLACES.contains(place)) {
      out.add(Map.entry(TO_LABELS, new Bytes.Out().str(name).bytes()));
    }
    return out;
  }

  private void emit(int target, byte[] payload, int lon5, int lat5) {
    switch (target) {
      case TO_NAMES -> names.add(Cells.tileIdAt(lon5, lat5, nameZoom), withPoint(payload, lon5, lat5));
      case TO_NUMBERS -> numbers.add(Cells.tileIdAt(lon5, lat5, numberZoom), withPoint(payload, lon5, lat5));
      default -> labels.add(new LabelPlace(new Bytes.In(payload).str(), lon5, lat5));
    }
  }

  private static int e5(double degrees) {
    return (int) Math.round(degrees * 1e5);
  }

  /** Runs both passes over {@code pbf}, keeping the ways' records in {@code tmp} between them. */
  void run(Path pbf, Path tmp, int threads) throws Exception {
    Path wayFile = tmp.resolve("ways.bin");
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    Semaphore inFlight = new Semaphore(threads * 4);
    AtomicReference<Throwable> failed = new AtomicReference<>();
    List<long[]> idChunks = Collections.synchronizedList(new ArrayList<>());
    try (
      OutputStream wayOut = new BufferedOutputStream(Files.newOutputStream(wayFile), 1 << 20);
      var source = OsmInputFile.readFrom(pbf)
    ) {
      source.forEachBlock(block -> {
        inFlight.acquireUninterruptibly();
        pool.submit(() -> {
          try {
            Bytes.Out wb = new Bytes.Out();
            LongArrayList ids = new LongArrayList();
            for (OsmElement e : block.decodeElements()) {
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
      pool.shutdownNow();
      throw new IllegalStateException(failed.get());
    }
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
    // sorted in place and made distinct at its front: the planet's ~250 M ids are 2 GB once, not twice
    Arrays.sort(wanted);
    int distinct = 0;
    for (int i = 0; i < wanted.length; i++) {
      if (i == 0 || wanted[i] != wanted[i - 1]) {
        wanted[distinct++] = wanted[i];
      }
    }
    final int unique = distinct;
    int[] lon = new int[unique], lat = new int[unique];
    Arrays.fill(lon, Integer.MIN_VALUE);
    // pass 2: the positions of the nodes the ways want; the file's nodes come before its ways
    AtomicBoolean pastNodes = new AtomicBoolean(false);
    try (var source = OsmInputFile.readFrom(pbf)) {
      source.forEachBlock(block -> {
        if (pastNodes.get()) {
          return;
        }
        inFlight.acquireUninterruptibly();
        pool.submit(() -> {
          try {
            // a block's nodes come in id order, so each search starts where the last one ended
            int from = 0;
            for (OsmElement e : block.decodeElements()) {
              if (!(e instanceof OsmElement.Node n)) {
                pastNodes.set(true);
                break;
              }
              if (from > 0 && wanted[from - 1] >= n.id()) {
                from = 0;
              }
              int i = gallop(wanted, from, unique, n.id());
              from = i >= 0 ? i + 1 : -i - 1;
              if (i >= 0) {
                lon[i] = e5(n.lon());
                lat[i] = e5(n.lat());
              }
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
    } finally {
      pool.shutdown();
    }
    if (failed.get() != null) {
      throw new IllegalStateException(failed.get());
    }
    // the ways, now with their positions
    try (InputStream in = new BufferedInputStream(Files.newInputStream(wayFile), 1 << 20)) {
      WayReader reader = new WayReader(in);
      while (reader.next()) {
        long sumLon = 0, sumLat = 0;
        boolean ok = true;
        for (long id : reader.ids) {
          int i = Arrays.binarySearch(wanted, 0, unique, id);
          if (i < 0 || lon[i] == Integer.MIN_VALUE) {
            ok = false;
            break;
          }
          sumLon += lon[i];
          sumLat += lat[i];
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
    Files.delete(wayFile);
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
