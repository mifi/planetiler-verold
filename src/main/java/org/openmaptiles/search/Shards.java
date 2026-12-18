package org.openmaptiles.search;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * The search archive's shards, as docs/search-format.md describes them: a name shard, a number shard and a towns
 * bucket, each written column by column (all of one field, then the next) so that gzip finds like next to like.
 * Positions are in 1e-5 degrees, each written as the difference from the one before it in the shard.
 */
public final class Shards {
  /** The format number, in each shard and in the archive's metadata; a change a reader would misread bumps it. */
  public static final int FORMAT = 1;
  public static final int NAMES = 1, NUMBERS = 2, TOWNS = 3;
  /** What a name entry is. */
  public static final int STREET = 0, SQUARE = 1, PLACE = 2, ADDRESS = 3;

  private Shards() {}

  /** A position in 1e-5 degrees. */
  public record Point(int lon5, int lat5) {}

  /** A town label: its text, and the GeoNames id of a cities500 town or 0. */
  public record Label(String text, long geonameId) {}

  /**
   * Where {@code count} of an entry's house numbers are: the number shard at this point, its entry of this folded name
   * and of the town of the label {@code town} (an index into the shard's label table).
   */
  public record NumberRef(Point point, int town, long count) {}

  /** One name entry. {@code labels} index the shard's label table, the nearest town's first. */
  public record NameEntry(String name, int kind, String type, List<String> aliases, List<Integer> labels,
    long numbers, List<NumberRef> numberRefs, List<Point> points) {}

  public record NameShard(Cells.Cell cell, List<Label> labels, List<NameEntry> entries) {}

  public record HouseNumber(String number, Point point) {}

  /** The house numbers of one street (or place) name around one town, in natural order. */
  public record NumberEntry(String name, long geonameId, List<HouseNumber> numbers) {}

  public record NumberShard(Cells.Cell cell, List<NumberEntry> entries) {}

  public record Town(String name, String country, String admin1, long population, long geonameId, Point point) {}

  /** A folded key and the town (an index into the bucket's towns) it finds. */
  public record TownKey(String key, int town) {}

  public record TownBucket(int index, List<Town> towns, List<TownKey> keys) {}

  private static final class Deltas {
    long lon = 0, lat = 0;

    void write(Bytes.Out out, Point p) {
      out.s(p.lon5() - lon).s(p.lat5() - lat);
      lon = p.lon5();
      lat = p.lat5();
    }

    Point read(Bytes.In in) {
      lon += in.s();
      lat += in.s();
      return new Point((int) lon, (int) lat);
    }
  }

  private static Bytes.Out header(int layer, Cells.Cell cell) {
    return new Bytes.Out().u(FORMAT).u(layer).u(cell.z()).u(cell.x()).u(cell.y());
  }

  private static Cells.Cell readHeader(Bytes.In in, int layer) {
    long format = in.u(), got = in.u();
    if (format != FORMAT || got != layer) {
      throw new IllegalArgumentException(
        "not a format " + FORMAT + " shard of layer " + layer + ": " + format + "/" + got);
    }
    return new Cells.Cell(in.ui(), in.ui(), in.ui());
  }

  public static byte[] encode(NameShard shard) {
    Bytes.Out out = header(NAMES, shard.cell());
    out.u(shard.labels().size());
    for (Label l : shard.labels()) {
      out.str(l.text()).u(l.geonameId());
    }
    Map<String, Integer> types = new LinkedHashMap<>();
    for (NameEntry e : shard.entries()) {
      types.putIfAbsent(e.type(), types.size());
    }
    out.u(types.size());
    types.keySet().forEach(out::str);
    List<NameEntry> entries = shard.entries();
    out.u(entries.size());
    entries.forEach(e -> out.str(e.name()));
    entries.forEach(e -> out.u(e.kind()).u(types.get(e.type())));
    for (NameEntry e : entries) {
      out.u(e.aliases().size());
      e.aliases().forEach(out::str);
    }
    for (NameEntry e : entries) {
      out.u(e.labels().size());
      e.labels().forEach(out::u);
    }
    entries.forEach(e -> out.u(e.numbers()));
    Deltas refs = new Deltas();
    for (NameEntry e : entries) {
      out.u(e.numberRefs().size());
      for (NumberRef r : e.numberRefs()) {
        refs.write(out, r.point());
        out.u(r.town()).u(r.count());
      }
    }
    Deltas points = new Deltas();
    for (NameEntry e : entries) {
      out.u(e.points().size());
      e.points().forEach(p -> points.write(out, p));
    }
    return out.bytes();
  }

  public static NameShard decodeNames(byte[] raw) {
    Bytes.In in = new Bytes.In(raw);
    Cells.Cell cell = readHeader(in, NAMES);
    List<Label> labels = new ArrayList<>();
    for (int i = in.ui(); i > 0; i--) {
      labels.add(new Label(in.str(), in.u()));
    }
    List<String> types = new ArrayList<>();
    for (int i = in.ui(); i > 0; i--) {
      types.add(in.str());
    }
    int n = in.ui();
    String[] names = new String[n];
    int[] kinds = new int[n];
    String[] typeOf = new String[n];
    for (int i = 0; i < n; i++) {
      names[i] = in.str();
    }
    for (int i = 0; i < n; i++) {
      kinds[i] = in.ui();
      typeOf[i] = types.get(in.ui());
    }
    List<List<String>> aliases = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      List<String> a = new ArrayList<>();
      for (int k = in.ui(); k > 0; k--) {
        a.add(in.str());
      }
      aliases.add(a);
    }
    List<List<Integer>> labelsOf = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      List<Integer> a = new ArrayList<>();
      for (int k = in.ui(); k > 0; k--) {
        a.add(in.ui());
      }
      labelsOf.add(a);
    }
    long[] numbers = new long[n];
    for (int i = 0; i < n; i++) {
      numbers[i] = in.u();
    }
    Deltas refDeltas = new Deltas();
    List<List<NumberRef>> refs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      List<NumberRef> a = new ArrayList<>();
      for (int k = in.ui(); k > 0; k--) {
        a.add(new NumberRef(refDeltas.read(in), in.ui(), in.u()));
      }
      refs.add(a);
    }
    Deltas pointDeltas = new Deltas();
    List<NameEntry> entries = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<Point> pts = new ArrayList<>();
      for (int k = in.ui(); k > 0; k--) {
        pts.add(pointDeltas.read(in));
      }
      entries.add(new NameEntry(names[i], kinds[i], typeOf[i], aliases.get(i), labelsOf.get(i), numbers[i],
        refs.get(i), pts));
    }
    return new NameShard(cell, labels, entries);
  }

  public static byte[] encode(NumberShard shard) {
    Bytes.Out out = header(NUMBERS, shard.cell());
    List<NumberEntry> entries = shard.entries();
    out.u(entries.size());
    entries.forEach(e -> out.str(e.name()));
    entries.forEach(e -> out.u(e.geonameId()));
    entries.forEach(e -> out.u(e.numbers().size()));
    entries.forEach(e -> e.numbers().forEach(h -> out.str(h.number())));
    Deltas deltas = new Deltas();
    entries.forEach(e -> e.numbers().forEach(h -> deltas.write(out, h.point())));
    return out.bytes();
  }

  public static NumberShard decodeNumbers(byte[] raw) {
    Bytes.In in = new Bytes.In(raw);
    Cells.Cell cell = readHeader(in, NUMBERS);
    int n = in.ui();
    String[] names = new String[n];
    long[] towns = new long[n];
    int[] counts = new int[n];
    for (int i = 0; i < n; i++) {
      names[i] = in.str();
    }
    for (int i = 0; i < n; i++) {
      towns[i] = in.u();
    }
    for (int i = 0; i < n; i++) {
      counts[i] = in.ui();
    }
    List<List<String>> numbers = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      List<String> a = new ArrayList<>();
      for (int k = 0; k < counts[i]; k++) {
        a.add(in.str());
      }
      numbers.add(a);
    }
    Deltas deltas = new Deltas();
    List<NumberEntry> entries = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      List<HouseNumber> h = new ArrayList<>();
      for (String number : numbers.get(i)) {
        h.add(new HouseNumber(number, deltas.read(in)));
      }
      entries.add(new NumberEntry(names[i], towns[i], h));
    }
    return new NumberShard(cell, entries);
  }

  public static byte[] encode(TownBucket bucket) {
    Bytes.Out out = new Bytes.Out().u(FORMAT).u(TOWNS).u(bucket.index());
    List<Town> towns = bucket.towns();
    out.u(towns.size());
    towns.forEach(t -> out.str(t.name()));
    towns.forEach(t -> out.str(t.country()));
    towns.forEach(t -> out.str(t.admin1()));
    towns.forEach(t -> out.u(t.population()));
    towns.forEach(t -> out.u(t.geonameId()));
    Deltas deltas = new Deltas();
    towns.forEach(t -> deltas.write(out, t.point()));
    out.u(bucket.keys().size());
    bucket.keys().forEach(k -> out.str(k.key()));
    bucket.keys().forEach(k -> out.u(k.town()));
    return out.bytes();
  }

  public static TownBucket decodeTowns(byte[] raw) {
    Bytes.In in = new Bytes.In(raw);
    long format = in.u(), layer = in.u();
    if (format != FORMAT || layer != TOWNS) {
      throw new IllegalArgumentException("not a format " + FORMAT + " towns bucket: " + format + "/" + layer);
    }
    int index = in.ui(), n = in.ui();
    String[] name = new String[n], country = new String[n], admin1 = new String[n];
    long[] population = new long[n], id = new long[n];
    for (int i = 0; i < n; i++) {
      name[i] = in.str();
    }
    for (int i = 0; i < n; i++) {
      country[i] = in.str();
    }
    for (int i = 0; i < n; i++) {
      admin1[i] = in.str();
    }
    for (int i = 0; i < n; i++) {
      population[i] = in.u();
    }
    for (int i = 0; i < n; i++) {
      id[i] = in.u();
    }
    Deltas deltas = new Deltas();
    List<Town> towns = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      towns.add(new Town(name[i], country[i], admin1[i], population[i], id[i], deltas.read(in)));
    }
    int k = in.ui();
    String[] keys = new String[k];
    for (int i = 0; i < k; i++) {
      keys[i] = in.str();
    }
    List<TownKey> townKeys = new ArrayList<>(k);
    for (int i = 0; i < k; i++) {
      townKeys.add(new TownKey(keys[i], in.ui()));
    }
    return new TownBucket(index, towns, townKeys);
  }

  /** Gzip at the highest level, as the shards are stored. */
  public static byte[] gzip(byte[] raw) {
    var bytes = new ByteArrayOutputStream(raw.length / 2 + 64);
    try (var out = new GZIPOutputStream(bytes) {
      {
        def.setLevel(Deflater.BEST_COMPRESSION);
      }
    }) {
      out.write(raw);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bytes.toByteArray();
  }

  public static byte[] gunzip(byte[] gz) {
    try (var in = new GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * House numbers in natural order: by the number they start with (none first), then by the rest as text, so 2 &lt; 2A
   * &lt; 2B &lt; 10.
   */
  public static int compareNumbers(String a, String b) {
    int da = digits(a), db = digits(b);
    if ((da == 0) != (db == 0)) {
      return da == 0 ? -1 : 1;
    }
    String na = stripZeros(a.substring(0, da)), nb = stripZeros(b.substring(0, db));
    int c = na.length() != nb.length() ? Integer.compare(na.length(), nb.length()) : na.compareTo(nb);
    if (c == 0) {
      c = a.substring(da).compareTo(b.substring(db));
    }
    return c != 0 ? c : a.compareTo(b);
  }

  private static int digits(String s) {
    int i = 0;
    while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
      i++;
    }
    return i;
  }

  private static String stripZeros(String s) {
    int i = 0;
    while (i < s.length() - 1 && s.charAt(i) == '0') {
      i++;
    }
    return s.substring(i);
  }
}
