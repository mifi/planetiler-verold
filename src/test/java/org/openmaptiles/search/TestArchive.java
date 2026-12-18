package org.openmaptiles.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onthegomap.planetiler.pmtiles.Pmtiles;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A search archive read as a client would by docs/search-format.md: its directory entries and tiles, gunzipped. */
record TestArchive(Pmtiles.Header header, JsonNode metadata, List<Pmtiles.Entry> entries, Map<Long, byte[]> tiles) {
  TestArchive(byte[] file) {
    this(Pmtiles.Header.fromBytes(file), metadata(file), new ArrayList<>(), new HashMap<>());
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
      tiles.put(e.tileId(), Shards.gunzip(Arrays.copyOfRange(file, at, at + e.length())));
    }
  }

  private static JsonNode metadata(byte[] file) {
    var h = Pmtiles.Header.fromBytes(file);
    try {
      return new ObjectMapper().readTree(Shards.gunzip(Arrays.copyOfRange(file, (int) h.jsonMetadataOffset(),
        (int) (h.jsonMetadataOffset() + h.jsonMetadataLength()))));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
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
    return found != null && id < found.tileId() + found.runLength() ? tiles.get(found.tileId()) : null;
  }

  List<Shards.NameShard> names() {
    return entries.stream().filter(e -> e.tileId() >= Cells.base(14) && e.tileId() < Cells.base(15))
      .map(e -> Shards.decodeNames(tiles.get(e.tileId()))).toList();
  }

  List<Shards.NumberShard> numbers() {
    return entries.stream().filter(e -> e.tileId() >= Cells.base(15))
      .map(e -> Shards.decodeNumbers(tiles.get(e.tileId()))).toList();
  }

  Shards.NumberShard numbersAt(Shards.Point p) {
    byte[] raw = at(Cells.tileIdAt(p.lon5(), p.lat5(), 15));
    return raw == null ? null : Shards.decodeNumbers(raw);
  }

  /** The key list: bucket b's key. */
  List<String> bucketKeys() {
    return Shards.decodeKeys(tiles.get(Cells.numbered(9, 0)));
  }

  Shards.WordBucket bucket(int b) {
    return Shards.decodeWords(tiles.get(Cells.numbered(9, 1 + b)));
  }

  /** The bucket a key is in: the longest bucket key it begins with. */
  int bucketOf(String key) {
    List<String> keys = bucketKeys();
    int best = -1;
    for (int b = 0; b < keys.size(); b++) {
      if (key.startsWith(keys.get(b)) && (best < 0 || keys.get(b).length() > keys.get(best).length())) {
        best = b;
      }
    }
    return best;
  }

  int bucketBytes(int b) {
    return entries.stream().filter(e -> e.tileId() == Cells.numbered(9, 1 + b)).findFirst().orElseThrow().length();
  }

  /** The number entry a ref of an entry of this name points to, or null. */
  Shards.NumberEntry resolve(String name, Shards.NumberRef ref, List<Shards.Label> labels) {
    var numbers = numbersAt(ref.point());
    if (numbers == null) {
      return null;
    }
    long town = labels.get(ref.label()).geonameId();
    return numbers.entries().stream()
      .filter(n -> Fold.nameKey(n.name()).equals(Fold.nameKey(name)) && n.geonameId() == town).findFirst()
      .orElse(null);
  }
}
