package org.openmaptiles.search;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntBinaryOperator;
import java.util.function.LongUnaryOperator;

/**
 * The word index (docs/search-format.md, Word index): every entry of the names layer merged over the planet by the rule
 * of "Entries across shards", and the towns, POIs and postcodes, each listed under its keys, the lists put in buckets
 * by the keys' first characters.
 * <p>
 * In three steps over two sorts. {@link #merge} reads the parts (the name shards' entries and the other kinds) sorted
 * by nameKey, merges each name's, and writes each merged entry once a key into the keys sort, ordered by key, whole
 * names first, importance, then as a bucket's entries are. {@link #plan} reads that once to size each prefix of the
 * keys and choose the bucket keys; {@link #build} reads it again, holding the buckets open along the current key's
 * prefixes, and writes each bucket when the keys move past it, splitting off its largest child once more while it is
 * over {@code wordBytes} gzipped.
 */
final class WordIndex {
  /** The types of path a street may be: left out of the word index with no house numbers and no wikidata. */
  static final Set<String> PATHS = Set.of("footway", "path", "steps", "cycleway", "bridleway", "track", "service",
    "corridor", "platform");
  /** The places left out of the word index with no house numbers. */
  static final Set<String> MINOR_PLACES = Set.of("locality", "isolated_dwelling");
  /** How far an address entry's numbers move to an entry of their name, of any town. */
  static final double MOVE_KM = 1;
  /**
   * How near two streets of one name and different towns are joined as one (rule 3): their points are one a grid cell
   * of about 300 m, and the middles of long ways, so a continuous street's parts lie up to about that far apart.
   */
  static final double JOIN_KM = 0.5;

  /** A part of an entry: one name shard's entry, a town, a POI or a postcode. */
  static final class Part {
    String name;
    int kind;
    String type = "";
    final List<String> aliases = new ArrayList<>();
    /** Its town, an index into {@link Towns}, or -1. */
    int town = -1;
    /** A street joined across towns: its other towns, nearest first. */
    final List<Integer> towns = new ArrayList<>();
    long qid;
    long population;
    long numbers;
    final List<Shards.Point> points = new ArrayList<>();
    final List<Ref> refs = new ArrayList<>();
  }

  /** A number ref: a point in its number entry's cell (one of its addresses), its town (or -1) and its length. */
  record Ref(Shards.Point point, int town, long count) {}

  /** A 64-bit hash of a name key, the parts sort's key: a name's parts sort next to each other. */
  static long hash(String nameKey) {
    long h = 0xcbf29ce484222325L;
    for (int i = 0; i < nameKey.length(); i++) {
      h = (h ^ nameKey.charAt(i)) * 0x100000001b3L;
    }
    return h;
  }

  static void add(KeySort parts, Part p) {
    String nameKey = Fold.nameKey(p.name);
    Bytes.Out out = new Bytes.Out().str(nameKey).u(p.kind).s(p.town).str(p.type).str(p.name).u(p.aliases.size());
    p.aliases.forEach(out::str);
    out.u(p.qid).u(p.population).u(p.numbers).u(p.points.size());
    p.points.forEach(pt -> out.i32(pt.lon5()).i32(pt.lat5()));
    out.u(p.refs.size());
    p.refs.forEach(r -> out.i32(r.point().lon5()).i32(r.point().lat5()).s(r.town()).u(r.count()));
    parts.add(hash(nameKey), out.bytes());
  }

  private static Part part(byte[] bytes) {
    Bytes.In in = new Bytes.In(bytes);
    in.str();
    Part p = new Part();
    p.kind = in.ui();
    p.town = (int) in.s();
    p.type = in.str();
    p.name = in.str();
    for (int i = in.ui(); i > 0; i--) {
      p.aliases.add(in.str());
    }
    p.qid = in.u();
    p.population = in.u();
    p.numbers = in.u();
    for (int i = in.ui(); i > 0; i--) {
      p.points.add(new Shards.Point(in.i32(), in.i32()));
    }
    for (int i = in.ui(); i > 0; i--) {
      p.refs.add(new Ref(new Shards.Point(in.i32(), in.i32()), (int) in.s(), in.u()));
    }
    return p;
  }

  private static String nameKeyOf(byte[] part) {
    return new Bytes.In(part).str();
  }

  /**
   * An entry's importance, 0-255, larger first: {@code round(10 log10(1 + P) + 5 log10(1 + N)) + bonus}, with N its
   * house numbers and P a town's population; a place's population, else 1,000 for a village and 100 for a hamlet; a
   * POI's QRank a tenth; else a tenth of its nearest town's population. Bonus: town and POI +10, a path -5 (+10 with
   * wikidata).
   */
  static int importance(int kind, String type, long population, long qrank, long qid, long townPopulation,
    long numbers) {
    double p = switch (kind) {
      case Shards.TOWN -> population;
      case Shards.PLACE -> population > 0 ? population : "village".equals(type) ? 1000 : "hamlet".equals(type) ? 100 :
        townPopulation / 10.0;
      case Shards.POI -> qrank > 0 ? qrank / 10.0 : townPopulation / 10.0;
      default -> townPopulation / 10.0;
    };
    int bonus = kind == Shards.TOWN || kind == Shards.POI ? 10 : 0;
    if (kind == Shards.STREET && PATHS.contains(type)) {
      bonus += qid != 0 ? 10 : -5;
    }
    long v = Math.round(10 * Math.log10(1 + p) + 5 * Math.log10(1 + numbers)) + bonus;
    return (int) Math.clamp(v, 0, 255);
  }

  /** A merged entry as the keys sort holds it, once a key: what a bucket needs of it. */
  static final class Entry {
    long id;
    String name;
    String nameKey;
    int kind;
    String type;
    List<String> aliases;
    int town;
    /** A joined street's other towns, nearest first. */
    List<Integer> towns;
    long numbers;
    Shards.Point first;
    List<Ref> refs;
    int importance;
    long population;
    /** The bytes it is planned at in a bucket of the key it was read for: all but the aliases without that key. */
    int size;
  }

  private final Towns towns;
  private final IntBinaryOperator numberCell;
  private final int most, top;
  private final long wordBytes;
  private final double plan;
  private final Path tmp;
  final Map<Integer, Long> entriesByKind = new TreeMap<>();
  /** Street parts joined into another of their name across towns (rule 3). */
  long joined = 0;
  long keyCount = 0, listed = 0, cutKeys = 0, longest = 0, copies = 0, bucketEntriesMost = 0, plannedBytes = 0,
    gzippedBytes = 0;
  String longestKey = "";
  /** The bucket keys, and where each bucket's body is in the bodies file. */
  final TreeMap<String, long[]> buckets = new TreeMap<>();

  WordIndex(Towns towns, IntBinaryOperator numberCell, int most, int top, long wordBytes, double plan, Path tmp) {
    this.towns = towns;
    this.numberCell = numberCell;
    this.most = most;
    this.top = top;
    this.wordBytes = wordBytes;
    this.plan = plan;
    this.tmp = tmp;
  }

  private long geonameId(int town) {
    return town < 0 ? 0 : towns.id[town];
  }

  // ---- the merge ----

  /** Merges each name's parts and writes the merged entries, once a key, into {@code keys}. */
  void merge(KeySort parts, KeySort keys, LongUnaryOperator qrank) {
    long[] id = {0};
    List<byte[]> group = new ArrayList<>();
    String groupKey = null;
    for (KeySort.Item item : parts) {
      String nameKey = nameKeyOf(item.value());
      if (!nameKey.equals(groupKey) && !group.isEmpty()) {
        mergeName(group, keys, qrank, id);
        group.clear();
      }
      groupKey = nameKey;
      group.add(item.value());
    }
    if (!group.isEmpty()) {
      mergeName(group, keys, qrank, id);
    }
  }

  /** One name's parts merged: the same kind and town are one entry, then address entries' refs move (rule 2). */
  private void mergeName(List<byte[]> group, KeySort keys, LongUnaryOperator qrank, long[] nextId) {
    Map<Long, List<Part>> byIdentity = new TreeMap<>();
    for (byte[] b : group) {
      Part p = part(b);
      byIdentity.computeIfAbsent(((long) p.kind << 40) | geonameId(p.town), k -> new ArrayList<>()).add(p);
    }
    Map<Long, Part> merged = new LinkedHashMap<>();
    byIdentity.forEach((k, list) -> merged.put(k, combine(list)));
    for (Part a : merged.values()) {
      if (a.kind != Shards.ADDRESS) {
        continue;
      }
      for (Iterator<Ref> it = a.refs.iterator(); it.hasNext();) {
        Ref r = it.next();
        Part to = null;
        for (int kind : new int[]{Shards.STREET, Shards.SQUARE, Shards.PLACE}) {
          to = to != null ? to : merged.get(((long) kind << 40) | geonameId(r.town()));
        }
        if (to == null) {
          double best = MOVE_KM;
          for (Part p : merged.values()) {
            if (p.kind <= Shards.PLACE) {
              for (Shards.Point q : p.points) {
                double km = SearchArchive.km(q.lon5(), q.lat5(), r.point().lon5(), r.point().lat5());
                if (km <= best) {
                  best = km;
                  to = p;
                }
              }
            }
          }
        }
        if (to != null) {
          to.refs.add(r);
          to.numbers += r.count();
          a.numbers -= r.count();
          it.remove();
        }
      }
    }
    join(merged);
    for (Part p : merged.values()) {
      boolean gone = (p.kind == Shards.ADDRESS && p.refs.isEmpty()) ||
        (p.numbers == 0 && p.kind == Shards.STREET && PATHS.contains(p.type) && p.qid == 0) ||
        (p.numbers == 0 && p.kind == Shards.PLACE && MINOR_PLACES.contains(p.type));
      if (!gone) {
        long rank = p.kind == Shards.POI ? qrank.applyAsLong(p.qid) : 0;
        Entry e = new Entry();
        e.id = nextId[0]++;
        e.name = p.name;
        e.nameKey = Fold.nameKey(p.name);
        e.kind = p.kind;
        e.type = p.type;
        e.aliases = p.aliases;
        e.town = p.town;
        e.towns = p.towns;
        e.numbers = p.numbers;
        e.first = p.points.getFirst();
        e.refs = p.refs;
        e.population = p.population;
        e.importance = importance(p.kind, p.type, p.population, rank, p.qid,
          p.town < 0 ? 0 : towns.population[p.town], p.numbers);
        entriesByKind.merge(p.kind, 1L, Long::sum);
        writeKeys(e, keys);
      }
    }
  }

  /**
   * Rule 3: the streets of one name whose points lie within {@link #JOIN_KM} of each other, chaining along the street,
   * are one entry whatever their towns: the parts combined, its towns those of the parts, its own first and the others
   * by their distance from its first point. Points meet in a grid of that size, so a common name costs its points, not
   * their pairs.
   */
  private void join(Map<Long, Part> merged) {
    List<Long> ids = new ArrayList<>();
    merged.forEach((id, p) -> {
      if (p.kind == Shards.STREET) {
        ids.add(id);
      }
    });
    if (ids.size() < 2) {
      return;
    }
    int[] parent = new int[ids.size()];
    for (int i = 0; i < parent.length; i++) {
      parent[i] = i;
    }
    double cell = JOIN_KM / 111.32;
    Map<Long, List<int[]>> grid = new HashMap<>();
    for (int i = 0; i < ids.size(); i++) {
      List<Shards.Point> points = merged.get(ids.get(i)).points;
      for (int k = 0; k < points.size(); k++) {
        Shards.Point p = points.get(k);
        double lat = p.lat5() / 1e5;
        long y = (long) Math.floor(lat / cell), x = (long) Math.floor(p.lon5() / 1e5 * Math.cos(Math.toRadians(lat)) /
          cell);
        for (long dy = -1; dy <= 1; dy++) {
          for (long dx = -1; dx <= 1; dx++) {
            for (int[] other : grid.getOrDefault(((x + dx) << 32) ^ (y + dy), List.of())) {
              Shards.Point q = merged.get(ids.get(other[0])).points.get(other[1]);
              if (root(parent, other[0]) != root(parent, i) &&
                SearchArchive.km(p.lon5(), p.lat5(), q.lon5(), q.lat5()) <= JOIN_KM) {
                parent[root(parent, other[0])] = root(parent, i);
              }
            }
          }
        }
        grid.computeIfAbsent((x << 32) ^ y, c -> new ArrayList<>()).add(new int[]{i, k});
      }
    }
    Map<Integer, List<Part>> streets = new TreeMap<>();
    for (int i = 0; i < ids.size(); i++) {
      streets.computeIfAbsent(root(parent, i), r -> new ArrayList<>()).add(merged.get(ids.get(i)));
    }
    for (List<Part> street : streets.values()) {
      if (street.size() > 1) {
        joined += street.size() - 1;
        street.forEach(p -> merged.values().remove(p));
        Part one = combine(street);
        Shards.Point at = one.points.getFirst();
        street.stream().map(p -> p.town).filter(t -> t >= 0 && t != one.town).distinct()
          .sorted(Comparator.comparingDouble((Integer t) -> SearchArchive.km(towns.lon5[t], towns.lat5[t], at.lon5(),
            at.lat5())).thenComparingInt(t -> t))
          .forEach(one.towns::add);
        merged.put(((long) Shards.STREET << 40) | geonameId(one.town), one);
      }
    }
  }

  private static int root(int[] parent, int i) {
    while (parent[i] != i) {
      parent[i] = parent[parent[i]];
      i = parent[i];
    }
    return i;
  }

  /**
   * Parts of one identity as one entry: the name and first point of the one with the most house numbers (then points);
   * the most significant type among them ({@link Extract#significance}); their points, aliases and refs together.
   */
  private static Part combine(List<Part> list) {
    list.sort(Comparator.comparingLong((Part p) -> -p.numbers).thenComparingInt(p -> -p.points.size())
      .thenComparing(p -> p.name).thenComparingInt(p -> p.points.getFirst().lon5())
      .thenComparingInt(p -> p.points.getFirst().lat5()));
    Part m = new Part();
    Part main = list.getFirst();
    m.name = main.name;
    m.kind = main.kind;
    m.type = main.type;
    m.town = main.town;
    Set<String> aliases = new LinkedHashSet<>();
    Set<Shards.Point> points = new LinkedHashSet<>();
    for (Part p : list) {
      if (Extract.significance(p.type) < Extract.significance(m.type)) {
        m.type = p.type;
      }
      aliases.addAll(p.aliases);
      points.addAll(p.points);
      m.refs.addAll(p.refs);
      m.numbers += p.numbers;
      m.qid = Math.max(m.qid, p.qid);
      m.population = Math.max(m.population, p.population);
    }
    aliases.remove(m.name);
    m.aliases.addAll(aliases);
    m.points.addAll(points);
    return m;
  }

  // ---- the keys sort ----

  /** A string as bytes that sort as its UTF-16 code units do (Arrays.compare is signed), ended by the least. */
  private static void sortable(Bytes.Out out, String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      out.raw(new byte[]{(byte) ((c >>> 8) ^ 0x80), (byte) ((c & 0xFF) ^ 0x80)}, false);
    }
    out.raw(new byte[]{(byte) 0x80, (byte) 0x80}, false);
  }

  private static String readSortable(byte[] b, int[] at) {
    StringBuilder s = new StringBuilder();
    for (;;) {
      char c = (char) ((((b[at[0]] ^ 0x80) & 0xFF) << 8) | ((b[at[0] + 1] ^ 0x80) & 0xFF));
      at[0] += 2;
      if (c == 0) {
        return s.toString();
      }
      s.append(c);
    }
  }

  /**
   * Each key of an entry: key, whole name or not, importance, name key, kind, town, id; then the bytes it is planned at
   * in that key's bucket (the entry but the aliases without that key), and the entry.
   */
  private void writeKeys(Entry e, KeySort keys) {
    Set<String> whole = new HashSet<>();
    Map<String, Long> aliasBytes = new TreeMap<>();
    for (String key : Fold.keys(e.name)) {
      aliasBytes.put(key, 0L);
    }
    whole.add(Fold.wholeKey(e.name));
    long allAliases = 0;
    for (String alias : e.aliases) {
      long bytes = 1 + utf8(alias);
      allAliases += bytes;
      whole.add(Fold.wholeKey(alias));
      for (String key : Fold.keys(alias)) {
        aliasBytes.merge(key, bytes, Long::sum);
      }
    }
    Bytes.Out payload = new Bytes.Out().u(e.id).str(e.name).u(e.kind).str(e.type).u(e.aliases.size());
    e.aliases.forEach(payload::str);
    payload.s(e.town).u(e.towns.size());
    e.towns.forEach(payload::u);
    payload.u(e.numbers).i32(e.first.lon5()).i32(e.first.lat5()).u(e.refs.size());
    e.refs.forEach(r -> payload.i32(r.point().lon5()).i32(r.point().lat5()).s(r.town()).u(r.count()));
    byte[] body = payload.u(e.importance).u(e.population).bytes();
    for (var key : aliasBytes.entrySet()) {
      Bytes.Out out = new Bytes.Out();
      sortable(out, key.getKey());
      out.raw(new byte[]{(byte) (whole.contains(key.getKey()) ? -128 : -127), (byte) ((255 - e.importance) ^ 0x80)},
        false);
      sortable(out, e.nameKey);
      out.raw(new byte[]{(byte) (e.kind ^ 0x80)}, false);
      long town = geonameId(e.town);
      out.i32((int) (town >>> 32) ^ 0x80000000).i32((int) town).i32((int) (e.id >>> 32) ^ 0x80000000)
        .i32((int) e.id);
      out.u(body.length - allAliases + key.getValue()).raw(body, false);
      keys.add(0, out.bytes());
    }
  }

  private static int utf8(String s) {
    return s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
  }

  /** The key of a keys sort record. */
  private static String keyOf(byte[] record) {
    return readSortable(record, new int[]{0});
  }

  private static Entry entry(byte[] record) {
    int[] at = {0};
    readSortable(record, at);
    at[0] += 2;
    String nameKey = readSortable(record, at);
    at[0] += 1 + 16;
    Bytes.In in = new Bytes.In(record, at[0]);
    Entry e = new Entry();
    e.nameKey = nameKey;
    e.size = in.ui();
    e.id = in.u();
    e.name = in.str();
    e.kind = in.ui();
    e.type = in.str();
    e.aliases = new ArrayList<>();
    for (int i = in.ui(); i > 0; i--) {
      e.aliases.add(in.str());
    }
    e.town = (int) in.s();
    e.towns = new ArrayList<>();
    for (int i = in.ui(); i > 0; i--) {
      e.towns.add(in.ui());
    }
    e.numbers = in.u();
    e.first = new Shards.Point(in.i32(), in.i32());
    e.refs = new ArrayList<>();
    for (int i = in.ui(); i > 0; i--) {
      e.refs.add(new Ref(new Shards.Point(in.i32(), in.i32()), (int) in.s(), in.u()));
    }
    e.importance = in.ui();
    e.population = in.u();
    return e;
  }

  /** One key's list: its first {@code most} entries, and how many it has in all. */
  record KeyList(String key, List<Entry> kept, long total) {
    long bytes() {
      long n = key.length();
      for (Entry e : kept) {
        n += e.size;
      }
      return n;
    }
  }

  /** The keys sort, a key's list at a time. */
  Iterable<KeyList> lists(KeySort keys) {
    return () -> new Iterator<>() {
      final Iterator<KeySort.Item> items = keys.iterator();
      KeySort.Item next = items.hasNext() ? items.next() : null;

      @Override
      public boolean hasNext() {
        return next != null;
      }

      @Override
      public KeyList next() {
        String key = keyOf(next.value());
        List<Entry> kept = new ArrayList<>();
        long total = 0;
        while (next != null && keyOf(next.value()).equals(key)) {
          if (total++ < most) {
            kept.add(entry(next.value()));
          }
          next = items.hasNext() ? items.next() : null;
        }
        return new KeyList(key, kept, total);
      }
    };
  }

  // ---- choosing the bucket keys ----

  /** A prefix of keys while planning, and its children if it may be split. */
  private static final class Node {
    final String prefix;
    long bytes = 0;
    List<Node> children = new ArrayList<>();

    Node(String prefix) {
      this.prefix = prefix;
    }
  }

  private double planned(Node n) {
    return n.bytes * plan + (n.prefix.isEmpty() ? 0 : top * averageEntry * plan);
  }

  private double averageEntry = 0;

  /**
   * Sizes every prefix of the keys (a key's list at its bytes in the sort), keeping the children of the prefixes
   * planned over {@code wordBytes} only, and chooses the bucket keys from {@code ""} down.
   */
  void plan(KeySort keys) {
    List<Node> stack = new ArrayList<>(List.of(new Node("")));
    long entryBytes = 0, entries = 0;
    for (KeyList list : lists(keys)) {
      String key = list.key();
      while (stack.size() > 1 && !key.startsWith(stack.getLast().prefix)) {
        close(stack);
      }
      for (int at = stack.getLast().prefix.length(); at < key.length();) {
        at += Character.charCount(key.codePointAt(at));
        stack.add(new Node(key.substring(0, at)));
      }
      long bytes = list.bytes();
      for (Node n : stack) {
        n.bytes += bytes;
      }
      entryBytes += bytes - key.length();
      entries += list.kept().size();
      keyCount++;
      listed += list.kept().size();
      if (list.total() > most) {
        cutKeys++;
      }
      if (list.total() > longest) {
        longest = list.total();
        longestKey = key;
      }
    }
    while (stack.size() > 1) {
      close(stack);
    }
    averageEntry = entries == 0 ? 0 : (double) entryBytes / entries;
    buckets.put("", null);
    choose(stack.getFirst());
  }

  private void close(List<Node> stack) {
    Node n = stack.removeLast();
    if (planned(n) <= wordBytes) {
      n.children = null;
    }
    stack.getLast().children.add(n);
  }

  private void choose(Node n) {
    double stays = planned(n);
    if (stays <= wordBytes || n.children == null) {
      return;
    }
    List<Node> kids = new ArrayList<>(n.children);
    kids.sort(Comparator.comparingLong((Node k) -> -k.bytes).thenComparing(k -> k.prefix));
    for (Node kid : kids) {
      if (stays <= wordBytes) {
        break;
      }
      buckets.put(kid.prefix, null);
      stays -= kid.bytes * plan;
      choose(kid);
    }
  }

  // ---- the buckets ----

  /** The most important entries over the lists offered, each once. */
  private final class Top {
    final TreeSet<Entry> best = new TreeSet<>(bucketOrder);
    final Set<Long> ids = new HashSet<>();

    void offer(List<Entry> list) {
      for (Entry e : list) {
        if (ids.contains(e.id) || (best.size() >= top && bucketOrder.compare(e, best.last()) >= 0)) {
          continue;
        }
        best.add(e);
        ids.add(e.id);
        if (best.size() > top) {
          ids.remove(best.pollLast().id);
        }
      }
    }
  }

  /** A bucket's entries: most important first, then by name key, kind, town (and id). */
  private final Comparator<Entry> bucketOrder = Comparator.comparingInt((Entry e) -> -e.importance)
    .thenComparing(e -> e.nameKey).thenComparingInt(e -> e.kind).thenComparingLong(e -> geonameId(e.town))
    .thenComparingLong(e -> e.id);

  /** A bucket while it is open: its keys' lists, and the top over every key that begins with its key. */
  private final class Bucket {
    final String key;
    final TreeMap<String, KeyList> lists = new TreeMap<>();
    final Top top;
    boolean split = false;

    Bucket(String key) {
      this.key = key;
      this.top = key.isEmpty() ? null : new Top();
    }
  }

  private OutputStream bodies;
  private long bodiesAt = 0;

  /** Writes every bucket's body (all but its header) to {@code words.bodies} in {@code tmp}. */
  void build(KeySort keys) throws IOException {
    try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp.resolve("words.bodies")), 1 << 20)) {
      bodies = out;
      List<Bucket> open = new ArrayList<>(List.of(new Bucket("")));
      for (KeyList list : lists(keys)) {
        String key = list.key();
        while (open.size() > 1 && !key.startsWith(open.getLast().key)) {
          finish(open.removeLast());
        }
        for (int at = open.getLast().key.length(); at < key.length();) {
          at += Character.charCount(key.codePointAt(at));
          if (buckets.containsKey(key.substring(0, at))) {
            open.getLast().split = true;
            open.add(new Bucket(key.substring(0, at)));
          }
        }
        open.getLast().lists.put(key, list);
        for (Bucket b : open) {
          if (b.top != null) {
            b.top.offer(list.kept());
          }
        }
      }
      while (!open.isEmpty()) {
        finish(open.removeLast());
      }
    }
  }

  /**
   * Writes a bucket. While it comes out over {@code wordBytes} gzipped, splits off its children, the largest first,
   * until what stays is planned under it at the ratio this bucket gzipped at; then tries again.
   */
  private void finish(Bucket b) throws IOException {
    for (;;) {
      Body body = body(b);
      int gz = Shards.gzip(body.bytes()).length;
      Map<String, Long> children = new HashMap<>();
      long stays = 0;
      for (KeyList list : b.lists.values()) {
        stays += list.bytes();
        if (list.key().length() > b.key.length()) {
          int end = b.key.length() + Character.charCount(list.key().codePointAt(b.key.length()));
          children.merge(list.key().substring(0, end), list.bytes(), Long::sum);
        }
      }
      if (gz <= wordBytes || children.isEmpty()) {
        write(b, body, gz);
        return;
      }
      double ratio = (double) gz / stays;
      List<Map.Entry<String, Long>> largestFirst = new ArrayList<>(children.entrySet());
      largestFirst.sort(Comparator.comparingLong((Map.Entry<String, Long> c) -> -c.getValue())
        .thenComparing(Map.Entry::getKey));
      for (var c : largestFirst) {
        splitOff(b, c.getKey());
        stays -= c.getValue();
        if (stays * ratio <= wordBytes) {
          break;
        }
      }
    }
  }

  /** Makes a child of a bucket a bucket of its own, with the keys that begin with it. */
  private void splitOff(Bucket b, String key) throws IOException {
    Bucket child = new Bucket(key);
    for (var it = b.lists.values().iterator(); it.hasNext();) {
      KeyList list = it.next();
      if (list.key().startsWith(key)) {
        child.lists.put(list.key(), list);
        it.remove();
      }
    }
    child.lists.values().forEach(l -> child.top.offer(l.kept()));
    b.split = true;
    buckets.put(key, null);
    finish(child);
  }

  private void write(Bucket b, Body body, int gz) throws IOException {
    for (KeyList list : b.lists.values()) {
      plannedBytes += list.bytes();
    }
    gzippedBytes += gz;
    copies += body.entries();
    bucketEntriesMost = Math.max(bucketEntriesMost, body.entries());
    bodies.write(body.bytes());
    buckets.put(b.key, new long[]{bodiesAt, body.bytes().length});
    bodiesAt += body.bytes().length;
  }

  /** A bucket's tile but its header, and how many entries it holds. */
  private record Body(byte[] bytes, int entries) {}

  /** A bucket's tile but its header: the cut table and the entry columns. */
  private Body body(Bucket b) {
    Map<Long, Entry> listed = new LinkedHashMap<>();
    List<Shards.CutKey> cut = new ArrayList<>();
    for (KeyList list : b.lists.values()) {
      list.kept().forEach(e -> listed.putIfAbsent(e.id, e));
      if (list.total() > most) {
        cut.add(new Shards.CutKey(list.key(), list.total()));
      }
    }
    Set<Long> inTop = new HashSet<>();
    TreeSet<Entry> all = new TreeSet<>(bucketOrder);
    all.addAll(listed.values());
    if (b.split && b.top != null) {
      for (Entry e : b.top.best) {
        inTop.add(e.id);
        if (!listed.containsKey(e.id)) {
          all.add(e);
        }
      }
    }
    Map<Shards.Label, Integer> labels = new LinkedHashMap<>();
    List<Shards.Entry> entries = new ArrayList<>(all.size());
    for (Entry e : all) {
      List<String> aliases = new ArrayList<>();
      for (String alias : e.aliases) {
        for (String k : Fold.keys(alias)) {
          if (b.lists.containsKey(k) || (inTop.contains(e.id) && k.startsWith(b.key))) {
            aliases.add(alias);
            break;
          }
        }
      }
      List<Integer> mine = new ArrayList<>(1 + e.towns.size());
      if (e.town >= 0) {
        mine.add(labels.computeIfAbsent(towns.label(e.town), k -> labels.size()));
      }
      for (int t : e.towns) {
        mine.add(labels.computeIfAbsent(towns.label(t), k -> labels.size()));
      }
      List<Shards.NumberRef> refs = new ArrayList<>(e.refs.size());
      int firstCell = numberCell.applyAsInt(e.first.lon5(), e.first.lat5());
      for (Ref r : e.refs) {
        Shards.Point at = firstCell >= 0 && numberCell.applyAsInt(r.point().lon5(), r.point().lat5()) == firstCell ?
          e.first : r.point();
        refs.add(new Shards.NumberRef(at, labels.computeIfAbsent(refLabel(r.town()), k -> labels.size()),
          r.count()));
      }
      entries.add(new Shards.Entry(e.name, e.kind, e.type, aliases, mine, e.numbers, List.of(e.first), refs,
        e.importance, e.population));
    }
    return new Body(Shards.wordsBody(new Shards.WordBucket(0, cut, List.copyOf(labels.keySet()), entries)),
      entries.size());
  }

  /** The label a ref's town is: the town, or an empty one where it has none. */
  Shards.Label refLabel(int town) {
    return town < 0 ? new Shards.Label("", 0, "", null) : towns.label(town);
  }

  /**
   * The words layer, in bucket key order: the key list (tile 0), then each bucket with its header. Calls {@code tile}
   * with each tile's number and its gzipped bytes.
   */
  void tiles(TileSink tile) throws IOException {
    List<String> keys = new ArrayList<>(buckets.keySet());
    tile.add(0, Shards.gzip(Shards.encodeKeys(keys)));
    try (var in = java.nio.channels.FileChannel.open(tmp.resolve("words.bodies"))) {
      for (int b = 0; b < keys.size(); b++) {
        long[] at = buckets.get(keys.get(b));
        var body = java.nio.ByteBuffer.allocate(Math.toIntExact(at[1]));
        while (body.hasRemaining()) {
          in.read(body, at[0] + body.position());
        }
        byte[] header = Shards.wordsHeader(b);
        byte[] raw = new byte[header.length + body.capacity()];
        System.arraycopy(header, 0, raw, 0, header.length);
        System.arraycopy(body.array(), 0, raw, header.length, body.capacity());
        tile.add(1 + b, Shards.gzip(raw));
      }
    }
    Files.delete(tmp.resolve("words.bodies"));
  }

  interface TileSink {
    void add(int index, byte[] gz) throws IOException;
  }
}
