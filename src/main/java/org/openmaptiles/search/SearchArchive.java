package org.openmaptiles.search;

import com.carrotsearch.hppc.LongArrayList;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.pmtiles.Pmtiles;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Builds {@code search.pmtiles}, the static street and address search, from an OpenStreetMap file and GeoNames'
 * cities500: a name layer (streets, the names addresses use, squares and places below town, with points and town
 * labels), a number layer (the house numbers of each street with their positions) and a towns index, each layer at a
 * fixed zoom with one directory entry per quadtree cell. The format is docs/search-format.md.
 * <p>
 * {@code java -cp planetiler-openmaptiles-*-with-deps.jar org.openmaptiles.search.SearchArchive
 * --osm-path=planet.osm.pbf --cities=cities500.txt --output=search.pmtiles --tmpdir=tmp}
 */
public final class SearchArchive {
  /** How far a suburb or village labels a street. */
  private static final double LABEL_KM = 5;
  private static final ObjectMapper JSON = new ObjectMapper();

  private final Towns towns;
  private final int nameZoom, numberZoom, townsZoom;
  private final long target;
  /** A towns bucket's gzipped size at most, unless one key's towns alone are more. */
  private final long bucketBytes;
  private final double nameWeight, numberWeight;
  private final long alternatesFrom;
  private final Path tmp;
  private final Map<Long, List<Extract.LabelPlace>> labelGrid = new HashMap<>();
  private static final double LABEL_CELL = 0.05;
  private static final int LABEL_COLUMNS = (int) Math.round(360 / LABEL_CELL);
  /** The archive's entries: tile id, offset in its layer's data file, length, run length; and per layer stats. */
  private final Map<Integer, List<long[]>> entries = new TreeMap<>();
  private final Map<Integer, LongArrayList> sizes = new TreeMap<>();

  SearchArchive(Towns towns, int nameZoom, int numberZoom, int townsZoom, long target, long bucketBytes,
    double nameWeight, double numberWeight, long alternatesFrom, Path tmp) {
    this.bucketBytes = bucketBytes;
    this.alternatesFrom = alternatesFrom;
    this.towns = towns;
    this.nameZoom = nameZoom;
    this.numberZoom = numberZoom;
    this.townsZoom = townsZoom;
    this.target = target;
    this.nameWeight = nameWeight;
    this.numberWeight = numberWeight;
    this.tmp = tmp;
  }

  public static void main(String[] args) throws Exception {
    run(Arguments.fromArgs(args));
  }

  /** Builds the archive the arguments say; whatever happens, leaves nothing of its own in the temp directory. */
  static void run(Arguments arguments) throws Exception {
    Path osm = arguments.inputFile("osm_path", "the OpenStreetMap .osm.pbf to read", null);
    Path cities = arguments.inputFile("cities", "GeoNames' cities500.txt (unzipped)", null);
    Path output = arguments.file("output", "the search archive to write", Path.of("search.pmtiles"));
    Path tmp = arguments.file("tmpdir", "where the sorts and the ways wait", Path.of("tmp-search"));
    int threads = arguments.getInteger("threads", "threads reading the OpenStreetMap file", 4);
    long target = arguments.getLong("shard_bytes", "a name or number shard's gzipped size to aim at", 100_000);
    long bucketBytes = arguments.getLong("bucket_bytes", "a towns bucket's gzipped size at most", 100_000);
    long sortBytes = arguments.getLong("sort_chunk_bytes", "how much a sort holds in memory", 512L << 20);
    double nameWeight = arguments.getDouble("name_weight", "gzipped bytes a name record is planned at", 6.5);
    double numberWeight = arguments.getDouble("number_weight", "gzipped bytes an address is planned at", 4.2);
    long alternatesFrom = arguments.getLong("town_alternates_population",
      "the towns of this many people or more are found by their alternate names too", 15_000);
    boolean madeTmp = !Files.exists(tmp);
    Files.createDirectories(tmp);
    long t0 = System.nanoTime();
    try (
      KeySort names = new KeySort(tmp, "names", sortBytes);
      KeySort numbers = new KeySort(tmp, "numbers", sortBytes)
    ) {
      Towns towns = Towns.load(cities);
      SearchArchive build = new SearchArchive(towns, 14, 15, 8, target, bucketBytes, nameWeight, numberWeight,
        alternatesFrom, tmp);
      Extract extract = new Extract(names, numbers, build.nameZoom, build.numberZoom);
      extract.run(osm, tmp, threads);
      log(t0,
        "extracted: %d name records, %d addresses, %d suburbs and villages (%d from nodes, %d from ways, %d ways" +
          " missing nodes)",
        names.count(), numbers.count(), extract.labels.size(), extract.nodes.get(),
        extract.ways.get(), extract.missing.get());
      build.indexLabels(extract.labels);
      numbers.finish();
      build.numbers(numbers, names);
      log(t0, "numbers: %d shards; sort on disk %d MB", build.entries.get(Shards.NUMBERS).size(),
        numbers.diskBytes() >> 20);
      names.finish();
      build.names(names);
      log(t0, "names: %d shards", build.entries.get(Shards.NAMES).size());
      List<String> firstKeys = build.towns();
      log(t0, "towns: %d buckets", firstKeys.size());
      build.write(output, osm.getFileName().toString(), firstKeys);
      log(t0, "wrote %s, %d bytes", output, Files.size(output));
    } finally {
      for (String file : List.of("ways.bin", "towns.data", "names.data", "numbers.data")) {
        Files.deleteIfExists(tmp.resolve(file));
      }
      if (madeTmp) {
        try (var left = Files.list(tmp)) {
          if (left.findAny().isEmpty()) {
            Files.delete(tmp);
          }
        }
      }
    }
  }

  private static void log(long t0, String format, Object... args) {
    System.err.printf(Locale.ROOT, "%6.1fs %s%n", (System.nanoTime() - t0) / 1e9, String.format(Locale.ROOT, format,
      args));
  }

  // ---- reading the records back ----

  /** A name record: a street, square or place from the file, or a group of addresses from the number layer. */
  record NameRecord(int kind, String type, String name, List<String> aliases, int town, long count,
    Map<String, Long> cities, int lon5, int lat5) {

    static NameRecord parse(byte[] v) {
      Bytes.In in = new Bytes.In(v);
      int kind = in.ui();
      String type = in.str(), name = in.str();
      List<String> aliases = new ArrayList<>();
      for (int i = in.ui(); i > 0; i--) {
        aliases.add(in.str());
      }
      int town = in.ui() - 1;
      long count = in.u();
      Map<String, Long> cities = new LinkedHashMap<>();
      for (int i = in.ui(); i > 0; i--) {
        cities.put(in.str(), in.u());
      }
      return new NameRecord(kind, type, name, aliases, town, count, cities, in.i32(), in.i32());
    }
  }

  /** An address record: its number, the street or place it is filed under, its city, its position. */
  record Address(String number, String name, String city, int lon5, int lat5) {
    static Address parse(byte[] v) {
      Bytes.In in = new Bytes.In(v);
      return new Address(in.str(), in.str(), in.str(), in.i32(), in.i32());
    }
  }

  /** The distinct tile ids of a sort and each one's planned weight, summed: what {@link Cells#plan} takes. */
  private static long[][] histogram(KeySort sort, double weight) {
    LongArrayList ids = new LongArrayList(), sums = new LongArrayList();
    sums.add(0);
    double total = 0;
    for (KeySort.Item item : sort) {
      total += weight;
      if (ids.isEmpty() || ids.get(ids.size() - 1) != item.key()) {
        ids.add(item.key());
        sums.add(Math.round(total));
      } else {
        sums.set(sums.size() - 1, Math.round(total));
      }
    }
    return new long[][]{ids.toArray(), sums.toArray()};
  }

  /** Calls {@code build} with each planned cell and the items in it, in tile id order. */
  private void eachCell(KeySort sort, int zoom, double weight, CellBuilder build) throws IOException {
    long[][] h = histogram(sort, weight);
    List<Cells.Cell> cells = Cells.plan(h[0], h[1], zoom, target);
    Iterator<KeySort.Item> items = sort.iterator();
    KeySort.Item next = items.hasNext() ? items.next() : null;
    for (Cells.Cell cell : cells) {
      long end = cell.first(zoom) + cell.runLength(zoom);
      List<KeySort.Item> in = new ArrayList<>();
      while (next != null && next.key() < end) {
        in.add(next);
        next = items.hasNext() ? items.next() : null;
      }
      build.build(cell, in);
    }
  }

  private interface CellBuilder {
    void build(Cells.Cell cell, List<KeySort.Item> items) throws IOException;
  }

  /** The items of each of a cell's children, in tile id order, for a cell whose shard came out too big. */
  private static List<Map.Entry<Cells.Cell, List<KeySort.Item>>> split(Cells.Cell cell, List<KeySort.Item> items,
    int zoom) {
    List<Map.Entry<Cells.Cell, List<KeySort.Item>>> out = new ArrayList<>();
    List<Cells.Cell> kids = new ArrayList<>(List.of(
      new Cells.Cell(cell.z() + 1, cell.x() * 2, cell.y() * 2),
      new Cells.Cell(cell.z() + 1, cell.x() * 2 + 1, cell.y() * 2),
      new Cells.Cell(cell.z() + 1, cell.x() * 2, cell.y() * 2 + 1),
      new Cells.Cell(cell.z() + 1, cell.x() * 2 + 1, cell.y() * 2 + 1)));
    kids.sort(Comparator.comparingLong(c -> c.first(zoom)));
    for (Cells.Cell kid : kids) {
      long first = kid.first(zoom), end = first + kid.runLength(zoom);
      List<KeySort.Item> in = items.stream().filter(i -> i.key() >= first && i.key() < end).toList();
      if (!in.isEmpty()) {
        out.add(Map.entry(kid, in));
      }
    }
    return out;
  }

  private boolean tooBig(byte[] gz, Cells.Cell cell, int zoom) {
    return gz.length > target * 5 / 4 && cell.z() < zoom;
  }

  // ---- the number layer ----

  /** The addresses of one name (folded) around one town in one number cell. */
  private static final class Group {
    final int town;
    final List<Address> addresses = new ArrayList<>();
    final Map<String, Long> cities = new LinkedHashMap<>();
    final Map<String, Long> spellings = new HashMap<>();
    String name;

    Group(int town) {
      this.town = town;
    }

    /** Its name: the spelling most of its addresses use (the first in order when as many use each). */
    String name() {
      return name != null ? name : (name = spellings.entrySet().stream()
        .min(Comparator.comparing((Map.Entry<String, Long> e) -> -e.getValue()).thenComparing(Map.Entry::getKey))
        .orElseThrow().getKey());
    }

    /** The address nearest the group's mean: a point in the number cell, which the name entry refers to it by. */
    Address middle() {
      double lon = addresses.stream().mapToDouble(Address::lon5).average().orElse(0);
      double lat = addresses.stream().mapToDouble(Address::lat5).average().orElse(0);
      return addresses.stream()
        .min(Comparator.comparingDouble((Address a) -> Math.hypot(a.lon5() - lon, a.lat5() - lat))
          .thenComparing(Address::number))
        .orElseThrow();
    }
  }

  private long geonameId(int town) {
    return town < 0 ? 0 : towns.id[town];
  }

  private void numbers(KeySort numbers, KeySort names) throws IOException {
    try (DataFile data = new DataFile(tmp.resolve("numbers.data"), Shards.NUMBERS)) {
      eachCell(numbers, numberZoom, numberWeight, (cell, items) -> numberCell(cell, items, data, names));
    }
  }

  private void numberCell(Cells.Cell cell, List<KeySort.Item> items, DataFile data, KeySort names)
    throws IOException {
    Map<String, Group> groups = new HashMap<>();
    for (KeySort.Item item : items) {
      Address a = Address.parse(item.value());
      int town = towns.nearest(a.lon5(), a.lat5());
      Group g = groups.computeIfAbsent(Fold.folded(a.name()) + '\0' + town, k -> new Group(town));
      g.addresses.add(a);
      g.spellings.merge(a.name(), 1L, Long::sum);
      if (!a.city().isEmpty()) {
        g.cities.merge(a.city(), 1L, Long::sum);
      }
    }
    List<Group> sorted = new ArrayList<>(groups.values());
    sorted.sort(Comparator.comparing((Group g) -> Fold.folded(g.name())).thenComparing(Group::name)
      .thenComparingLong(g -> geonameId(g.town)));
    List<Shards.NumberEntry> entries = new ArrayList<>();
    for (Group g : sorted) {
      g.addresses.sort(Comparator.comparing(Address::number, Shards::compareNumbers)
        .thenComparingInt(Address::lon5).thenComparingInt(Address::lat5));
      entries.add(new Shards.NumberEntry(g.name(), geonameId(g.town), g.addresses.stream()
        .map(a -> new Shards.HouseNumber(a.number(), new Shards.Point(a.lon5(), a.lat5()))).toList()));
    }
    byte[] gz = Shards.gzip(Shards.encode(new Shards.NumberShard(cell, entries)));
    if (tooBig(gz, cell, numberZoom)) {
      for (var kid : split(cell, items, numberZoom)) {
        numberCell(kid.getKey(), kid.getValue(), data, names);
      }
      return;
    }
    data.add(cell, numberZoom, gz);
    for (Group g : sorted) {
      Address middle = g.middle();
      names.add(Cells.tileIdAt(middle.lon5(), middle.lat5(), nameZoom), Extract.withPoint(
        Extract.nameRecord(Shards.ADDRESS, "", g.name(), List.of(), g.town + 1, g.addresses.size(), g.cities),
        middle.lon5(), middle.lat5()));
    }
  }

  // ---- the name layer ----

  private void indexLabels(List<Extract.LabelPlace> places) {
    for (Extract.LabelPlace p : places) {
      labelGrid.computeIfAbsent(labelKey(p.lon5() / 1e5, p.lat5() / 1e5), k -> new ArrayList<>()).add(p);
    }
  }

  private static long labelKey(double lon, double lat) {
    return labelKey(Math.floorMod((int) Math.floor(lon / LABEL_CELL), LABEL_COLUMNS),
      (int) Math.floor(lat / LABEL_CELL));
  }

  private static long labelKey(int x, int y) {
    return ((long) x << 32) | (y & 0xFFFFFFFFL);
  }

  /** Kilometres between two positions in 1e-5 degrees, on the local plane. */
  static double km(int lon1, int lat1, int lon2, int lat2) {
    double cos = Math.cos(Math.toRadians((lat1 + lat2) / 2e5));
    return Math.hypot(Towns.dLon5(lon1, lon2) / 1e5 * cos, (lat1 - lat2) / 1e5) * 111.32;
  }

  /** The nearest suburb or village within {@link #LABEL_KM}, or null. */
  private String nearestLabel(int lon5, int lat5) {
    double lon = lon5 / 1e5, lat = lat5 / 1e5, cos = Math.max(0.05, Math.cos(Math.toRadians(lat)));
    int gx = Math.floorMod((int) Math.floor(lon / LABEL_CELL), LABEL_COLUMNS), gy = (int) Math.floor(lat / LABEL_CELL);
    int rx = (int) Math.ceil(LABEL_KM / 111.32 / cos / LABEL_CELL),
      ry = (int) Math.ceil(LABEL_KM / 111.32 / LABEL_CELL);
    Extract.LabelPlace best = null;
    double bestKm = LABEL_KM;
    for (int dx = -rx; dx <= rx; dx++) {
      for (int dy = -ry; dy <= ry; dy++) {
        int column = Math.floorMod(gx + dx, LABEL_COLUMNS);
        for (Extract.LabelPlace p : labelGrid.getOrDefault(labelKey(column, gy + dy), List.of())) {
          double d = km(lon5, lat5, p.lon5(), p.lat5());
          if (d < bestKm || (d == bestKm && best != null && p.name().compareTo(best.name()) < 0)) {
            bestKm = d;
            best = p;
          }
        }
      }
    }
    return best == null ? null : best.name();
  }

  /** A name entry while a cell is built. */
  private static final class Entry {
    final String name;
    final int kind;
    String type;
    final int town;
    final Set<String> aliases = new LinkedHashSet<>();
    final List<Shards.Point> points = new ArrayList<>();
    final Set<Long> pointCells = new HashSet<>();
    /** Where its numbers are: a point in the number cell, and the town the number entry there is filed under. */
    final List<long[]> refs = new ArrayList<>();
    final Map<String, Long> cities = new LinkedHashMap<>();
    long numbers = 0;

    Entry(String name, int kind, String type, int town) {
      this.name = name;
      this.kind = kind;
      this.type = type;
      this.town = town;
    }

    /** Keeps a point unless one is already kept within about 500 m (a grid of 0.005° by 0.003°). */
    void point(int lon5, int lat5) {
      if (pointCells.add(labelKey(Math.floorDiv(lon5, 500), Math.floorDiv(lat5, 300)))) {
        points.add(new Shards.Point(lon5, lat5));
      }
    }
  }

  private void names(KeySort names) throws IOException {
    try (DataFile data = new DataFile(tmp.resolve("names.data"), Shards.NAMES)) {
      eachCell(names, nameZoom, nameWeight, (cell, items) -> nameCell(cell, items, data));
    }
  }

  private void nameCell(Cells.Cell cell, List<KeySort.Item> items, DataFile data) throws IOException {
    Map<String, Entry> byKey = new LinkedHashMap<>();
    List<NameRecord> groups = new ArrayList<>();
    for (KeySort.Item item : items) {
      NameRecord r = NameRecord.parse(item.value());
      if (r.kind() == Shards.ADDRESS) {
        groups.add(r);
        continue;
      }
      int town = towns.nearest(r.lon5(), r.lat5());
      String key = Fold.folded(r.name());
      Entry e = byKey.computeIfAbsent(r.kind() + "\0" + key + "\0" + town,
        k -> new Entry(r.name(), r.kind(), r.type(), town));
      e.point(r.lon5(), r.lat5());
      e.aliases.addAll(r.aliases());
      // a street is called what the most important of its ways is
      if (r.kind() == Shards.STREET && Extract.STREETS.indexOf(r.type()) < Extract.STREETS.indexOf(e.type)) {
        e.type = r.type();
      }
    }
    // a group of addresses joins the street, else square, else place of its folded name and town in this cell, else
    // makes an address entry of that name and town; a client merges across shards (docs/search-format.md)
    for (NameRecord g : groups) {
      String key = Fold.folded(g.name());
      Entry e = null;
      for (int kind : new int[]{Shards.STREET, Shards.SQUARE, Shards.PLACE}) {
        e = e != null ? e : byKey.get(kind + "\0" + key + "\0" + g.town());
      }
      if (e == null) {
        e = byKey.computeIfAbsent(Shards.ADDRESS + "\0" + key + "\0" + g.town(),
          k -> new Entry(g.name(), Shards.ADDRESS, "", g.town()));
        e.point(g.lon5(), g.lat5());
      }
      e.numbers += g.count();
      e.refs.add(new long[]{g.lon5(), g.lat5(), g.town(), g.count()});
      Entry into = e;
      g.cities().forEach((city, n) -> into.cities.merge(city, n, Long::sum));
    }
    List<Entry> list = new ArrayList<>(byKey.values());
    list.sort(Comparator.comparing((Entry e) -> Fold.folded(e.name)).thenComparing(e -> e.name)
      .thenComparingInt(e -> e.kind).thenComparingLong(e -> geonameId(e.town)));
    Map<Shards.Label, Integer> labels = new LinkedHashMap<>();
    List<Shards.NameEntry> entries = new ArrayList<>(list.size());
    for (Entry e : list) {
      List<Integer> mine = new ArrayList<>(3);
      List<String> said = new ArrayList<>(3);
      if (e.town >= 0) {
        mine.add(labels.computeIfAbsent(new Shards.Label(towns.name[e.town], towns.id[e.town]), k -> labels.size()));
        said.add(Fold.folded(towns.name[e.town]));
      }
      String city = null;
      for (var c : e.cities.entrySet()) {
        if (city == null || c.getValue() > e.cities.get(city) ||
          (c.getValue().equals(e.cities.get(city)) && c.getKey().compareTo(city) < 0)) {
          city = c.getKey();
        }
      }
      if (city != null && !said.contains(Fold.folded(city))) {
        mine.add(labels.computeIfAbsent(new Shards.Label(city, 0), k -> labels.size()));
        said.add(Fold.folded(city));
      }
      Shards.Point at = e.points.getFirst();
      String place = nearestLabel(at.lon5(), at.lat5());
      if (place != null && !said.contains(Fold.folded(place)) && !Fold.folded(place).equals(Fold.folded(e.name))) {
        mine.add(labels.computeIfAbsent(new Shards.Label(place, 0), k -> labels.size()));
      }
      e.refs.sort(Comparator.<long[]>comparingLong(r -> r[0]).thenComparingLong(r -> r[1]));
      List<Shards.NumberRef> refs = new ArrayList<>(e.refs.size());
      for (long[] r : e.refs) {
        int town = (int) r[2];
        refs.add(new Shards.NumberRef(new Shards.Point((int) r[0], (int) r[1]), labels.computeIfAbsent(
          new Shards.Label(town < 0 ? "" : towns.name[town], geonameId(town)), k -> labels.size()), r[3]));
      }
      entries.add(new Shards.NameEntry(e.name, e.kind, e.type, List.copyOf(e.aliases), mine, e.numbers, refs,
        e.points));
    }
    byte[] gz = Shards.gzip(Shards.encode(new Shards.NameShard(cell, List.copyOf(labels.keySet()), entries)));
    if (tooBig(gz, cell, nameZoom)) {
      for (var kid : split(cell, items, nameZoom)) {
        nameCell(kid.getKey(), kid.getValue(), data);
      }
      return;
    }
    data.add(cell, nameZoom, gz);
  }

  // ---- the towns index ----

  /** Writes the towns buckets; returns each one's first key. */
  private List<String> towns() throws IOException {
    record Row(String key, int town) {}
    List<Row> rows = new ArrayList<>();
    for (int i = 0; i < towns.size(); i++) {
      Set<String> keys = new LinkedHashSet<>();
      keys.add(Fold.folded(towns.name[i]));
      keys.add(Fold.folded(towns.ascii[i]));
      if (towns.population[i] >= alternatesFrom) {
        for (String alt : towns.alternates[i].split(",")) {
          keys.add(Fold.folded(alt.strip()));
        }
      }
      keys.remove("");
      for (String k : keys) {
        rows.add(new Row(k, i));
      }
    }
    rows.sort(Comparator.comparing(Row::key).thenComparingLong(r -> -towns.population[r.town()])
      .thenComparingInt(Row::town));
    // a bucket is the most rows from its start, ending where a key does, whose bucket gzips to bucketBytes at most:
    // found by doubling, then halving; a key's rows are never split, so a lookup's bucket holds all of its key
    int[] keyEnds = new int[rows.size() + 1];
    keyEnds[rows.size()] = rows.size();
    for (int i = rows.size() - 1; i >= 0; i--) {
      keyEnds[i] = i + 1 < rows.size() && rows.get(i + 1).key().equals(rows.get(i).key()) ? keyEnds[i + 1] : i + 1;
    }
    java.util.function.IntFunction<Integer> endAt = i -> i >= rows.size() ? rows.size() : keyEnds[Math.max(0, i - 1)];
    List<String> first = new ArrayList<>();
    List<byte[]> buckets = new ArrayList<>();
    int start = 0;
    while (start < rows.size()) {
      int from = start, index = first.size();
      java.util.function.IntFunction<byte[]> make = end -> bucket(
        rows.subList(from, end).stream().mapToInt(Row::town).toArray(),
        rows.subList(from, end).stream().map(Row::key).toList(), index);
      int fits = keyEnds[start];
      byte[] best = make.apply(fits);
      int over = -1;
      for (int step = 256; best.length <= bucketBytes && fits < rows.size(); step *= 2) {
        int end = endAt.apply(start + step);
        byte[] bigger = make.apply(end);
        if (bigger.length > bucketBytes) {
          over = end;
          break;
        }
        best = bigger;
        fits = end;
      }
      while (over > 0) {
        int mid = endAt.apply((fits + over) / 2);
        if (mid <= fits || mid >= over) {
          break;
        }
        byte[] tried = make.apply(mid);
        if (tried.length <= bucketBytes) {
          best = tried;
          fits = mid;
        } else {
          over = mid;
        }
      }
      first.add(rows.get(start).key());
      buckets.add(best);
      start = fits;
    }
    if (buckets.size() > Cells.numberedTiles(townsZoom)) {
      throw new IllegalStateException(buckets.size() + " towns buckets do not fit z" + townsZoom);
    }
    try (DataFile data = new DataFile(tmp.resolve("towns.data"), Shards.TOWNS)) {
      for (int i = 0; i < buckets.size(); i++) {
        data.add(Cells.numbered(townsZoom, i), 1, buckets.get(i));
      }
    }
    return first;
  }

  private byte[] bucket(int[] townOfRow, List<String> keys, int index) {
    Map<Integer, Integer> local = new LinkedHashMap<>();
    List<Shards.TownKey> rows = new ArrayList<>(keys.size());
    for (int i = 0; i < keys.size(); i++) {
      rows.add(new Shards.TownKey(keys.get(i), local.computeIfAbsent(townOfRow[i], k -> local.size())));
    }
    List<Shards.Town> list = new ArrayList<>(local.size());
    for (int t : local.keySet()) {
      list.add(new Shards.Town(towns.name[t], towns.country[t], towns.admin1[t], towns.population[t], towns.id[t],
        new Shards.Point(towns.lon5[t], towns.lat5[t])));
    }
    return Shards.gzip(Shards.encode(new Shards.TownBucket(index, list, rows)));
  }

  // ---- the archive ----

  /** One layer's shards, written one after another to a file of their own, with their directory entries. */
  private final class DataFile implements AutoCloseable {
    final OutputStream out;
    final int layer;
    long offset = 0;

    DataFile(Path path, int layer) throws IOException {
      this.out = new BufferedOutputStream(Files.newOutputStream(path), 1 << 20);
      this.layer = layer;
      entries.put(layer, new ArrayList<>());
      sizes.put(layer, new LongArrayList());
    }

    void add(Cells.Cell cell, int zoom, byte[] gz) throws IOException {
      add(cell.first(zoom), cell.runLength(zoom), gz);
    }

    void add(long tileId, long runLength, byte[] gz) throws IOException {
      out.write(gz);
      entries.get(layer).add(new long[]{tileId, offset, gz.length, runLength});
      sizes.get(layer).add(gz.length);
      offset += gz.length;
    }

    @Override
    public void close() throws IOException {
      out.close();
    }
  }

  private static final Map<Integer, String> LAYER_NAMES = Map.of(Shards.TOWNS, "towns", Shards.NAMES, "names",
    Shards.NUMBERS, "numbers");

  private void write(Path output, String source, List<String> firstKeys) throws IOException {
    // tile data: towns, names, numbers, which is tile id order (their zooms rise)
    List<Integer> layers = List.of(Shards.TOWNS, Shards.NAMES, Shards.NUMBERS);
    List<Pmtiles.Entry> all = new ArrayList<>();
    long base = 0, addressed = 0;
    for (int layer : layers) {
      for (long[] e : entries.get(layer)) {
        all.add(new Pmtiles.Entry(e[0], base + e[1], (int) e[2], Math.toIntExact(e[3])));
        addressed += e[3];
      }
      base += Files.size(tmp.resolve(LAYER_NAMES.get(layer) + ".data"));
    }
    all.sort(Comparator.comparingLong(Pmtiles.Entry::tileId));
    long tileBytes = base;
    Directories dirs = directories(all);
    Map<String, Object> layerMeta = new LinkedHashMap<>();
    layerMeta.put("names", ordered("zoom", nameZoom, "shards", entries.get(Shards.NAMES).size()));
    layerMeta.put("numbers", ordered("zoom", numberZoom, "shards", entries.get(Shards.NUMBERS).size()));
    layerMeta.put("towns", ordered("zoom", townsZoom, "buckets", firstKeys.size(), "first", firstKeys));
    Map<String, Object> meta = new LinkedHashMap<>();
    meta.put("name", "search");
    meta.put("imaginarium:search-format", Shards.FORMAT);
    meta.put("source", source);
    meta.put("built", LocalDate.now().toString());
    meta.put("attribution", "© OpenStreetMap contributors (ODbL); towns: GeoNames (CC BY 4.0)");
    meta.put("layers", layerMeta);
    byte[] metadata = Shards.gzip(JSON.writeValueAsBytes(meta));
    long rootOffset = 127, metaOffset = rootOffset + dirs.root.length, leafOffset = metaOffset + metadata.length,
      dataOffset = leafOffset + dirs.leaves.length;
    var header = new Pmtiles.Header((byte) 3, rootOffset, dirs.root.length, metaOffset, metadata.length, leafOffset,
      dirs.leaves.length, dataOffset, tileBytes, addressed, all.size(), all.size(), true, Pmtiles.Compression.GZIP,
      Pmtiles.Compression.GZIP, Pmtiles.TileType.UNKNOWN, (byte) townsZoom, (byte) numberZoom, -1_800_000_000,
      -850_511_287, 1_800_000_000, 850_511_287, (byte) 0, 0, 0);
    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(output), 1 << 20)) {
      out.write(header.toBytes());
      out.write(dirs.root);
      out.write(metadata);
      out.write(dirs.leaves);
      for (int layer : layers) {
        Files.copy(tmp.resolve(LAYER_NAMES.get(layer) + ".data"), out);
      }
    }
    for (int layer : layers) {
      Files.delete(tmp.resolve(LAYER_NAMES.get(layer) + ".data"));
      long[] s = sizes.get(layer).toArray();
      Arrays.sort(s);
      long sum = Arrays.stream(s).sum();
      System.err.printf(Locale.ROOT, "layer %-7s shards %6d bytes %,12d min %,7d p50 %,7d p90 %,7d max %,7d%n",
        LAYER_NAMES.get(layer), s.length, sum, s[0], s[s.length / 2], s[s.length * 9 / 10], s[s.length - 1]);
    }
    System.err.printf(Locale.ROOT, "header 127, root directory %,d, metadata %,d, leaf directories %,d (%d leaves)%n",
      dirs.root.length, metadata.length, dirs.leaves.length, dirs.leafCount);
  }

  /** A map of keys and values in the order given, so the metadata is the same byte for byte each build. */
  private static Map<String, Object> ordered(Object... keysAndValues) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      map.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return map;
  }

  record Directories(byte[] root, byte[] leaves, int leafCount) {}

  /** The root directory, and leaf directories when all entries do not fit in the first 16 KiB with the header. */
  static Directories directories(List<Pmtiles.Entry> all) {
    byte[] root = Shards.gzip(Pmtiles.directoryToBytes(all));
    if (root.length <= 16_384 - 127) {
      return new Directories(root, new byte[0], 0);
    }
    for (int leafSize = 4096;; leafSize = leafSize * 6 / 5) {
      List<Pmtiles.Entry> rootEntries = new ArrayList<>();
      var leaves = new java.io.ByteArrayOutputStream();
      for (int i = 0; i < all.size(); i += leafSize) {
        byte[] leaf = Shards.gzip(Pmtiles.directoryToBytes(all, i, Math.min(all.size(), i + leafSize)));
        rootEntries.add(new Pmtiles.Entry(all.get(i).tileId(), leaves.size(), leaf.length, 0));
        leaves.writeBytes(leaf);
      }
      root = Shards.gzip(Pmtiles.directoryToBytes(rootEntries));
      if (root.length <= 16_384 - 127) {
        return new Directories(root, leaves.toByteArray(), rootEntries.size());
      }
    }
  }
}
