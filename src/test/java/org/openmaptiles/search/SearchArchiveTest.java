package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onthegomap.planetiler.pmtiles.Pmtiles;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;

class SearchArchiveTest {

  @Test
  void testDirectoriesKeepRunLengths() {
    List<Pmtiles.Entry> entries = new ArrayList<>();
    long offset = 0;
    // enough z10 cells of a z15 layer that they need leaf directories
    for (int x = 0; x < 300; x++) {
      for (int y = 0; y < 100; y++) {
        var cell = new Cells.Cell(10, x * 3, y * 7);
        entries.add(new Pmtiles.Entry(cell.first(15), offset, 100 + x, Math.toIntExact(cell.runLength(15))));
        offset += 100 + x;
      }
    }
    entries.sort(Comparator.comparingLong(Pmtiles.Entry::tileId));
    var dirs = SearchArchive.directories(entries);
    assertTrue(dirs.root().length <= 16_384 - 127);
    assertTrue(dirs.leafCount() > 0);
    List<Pmtiles.Entry> root = Pmtiles.directoryFromBytes(Shards.gunzip(dirs.root()));
    List<Pmtiles.Entry> back = new ArrayList<>();
    for (Pmtiles.Entry leaf : root) {
      assertEquals(0, leaf.runLength());
      byte[] bytes = Arrays.copyOfRange(dirs.leaves(), (int) leaf.offset(), (int) leaf.offset() +
        leaf.length());
      back.addAll(Pmtiles.directoryFromBytes(Shards.gunzip(bytes)));
    }
    assertEquals(entries, back);
  }

  @Test
  void testKm() {
    // Oslo S to Lillestrøm's Storgata, about 17 km
    double km = SearchArchive.km(1_075_220, 5_991_100, 1_104_720, 5_995_457);
    assertTrue(km > 16 && km < 18, "km " + km);
  }
}
