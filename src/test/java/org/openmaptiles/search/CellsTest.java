package org.openmaptiles.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.onthegomap.planetiler.pmtiles.Pmtiles;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CellsTest {

  @ParameterizedTest
  @CsvSource({
    // the PMTiles spec's tile ids
    "0, 0, 0, 0",
    "1, 0, 0, 1",
    "1, 0, 1, 2",
    "1, 1, 1, 3",
    "1, 1, 0, 4",
    "2, 0, 0, 5",
    "3, 0, 0, 21",
  })
  void testTileIdIsPmtiles(int z, int x, int y, long id) {
    assertEquals(id, Cells.tileId(z, x, y));
    assertEquals(id == 0 ? 0 : Cells.base(z), Cells.tileId(z, 0, 0));
  }

  @ParameterizedTest
  @CsvSource({
    "9, 271, 146, 14",
    "4, 8, 4, 14",
    "11, 1100, 650, 15",
    "6, 33, 18, 9",
    "0, 0, 0, 3",
    "14, 8710, 4770, 15",
    "15, 17390, 9525, 15",
  })
  void testCellIsOneRunAtTheLayerZoom(int z, int x, int y, int layerZoom) {
    var cell = new Cells.Cell(z, x, y);
    long first = cell.first(layerZoom), run = cell.runLength(layerZoom);
    assertEquals(1L << (2 * (layerZoom - z)), run);
    // every descendant at the layer's zoom (at most the first 2^7 x 2^7 checked) is inside the run, and the run's
    // ends are descendants
    int k = 1 << (layerZoom - z), step = Math.max(1, k / 128);
    long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
    for (int i = 0; i < k; i += step) {
      for (int j = 0; j < k; j += step) {
        long id = Cells.tileId(layerZoom, x * k + i, y * k + j);
        assertTrue(id >= first && id < first + run, cell + " " + i + "," + j);
        min = Math.min(min, id);
        max = Math.max(max, id);
      }
    }
    if (step == 1) {
      assertEquals(first, min);
      assertEquals(first + run - 1, max);
    }
    assertEquals(cell, cellOf(first, run, layerZoom));
  }

  @Test
  void testPointLooksUpItsCell() {
    // Lillestrøm's Storgata in a z10 cell of a z14 layer: its z14 tile's id falls in the cell's entry
    var cell = new Cells.Cell(10, 543, 297);
    int lon5 = 1_104_720, lat5 = 5_995_457;
    long id = Cells.tileIdAt(lon5, lat5, 14);
    assertTrue(id >= cell.first(14) && id < cell.first(14) + cell.runLength(14));
    assertEquals(543, Cells.tileX(lon5 / 1e5, 10));
    assertEquals(297, Cells.tileY(lat5 / 1e5, 10));
    assertEquals(0, Cells.tileY(89.9, 3));
    assertEquals(7, Cells.tileY(-89.9, 3));
    assertEquals(7, Cells.tileX(180, 3));
  }

  /** The entry PMTiles' findTile answers with: the last at or before the id, if the id is within its run. */
  private static Pmtiles.Entry find(List<Pmtiles.Entry> entries, long id) {
    Pmtiles.Entry found = null;
    for (Pmtiles.Entry e : entries) {
      if (e.tileId() <= id) {
        found = e;
      }
    }
    return found != null && id < found.tileId() + found.runLength() ? found : null;
  }

  @Test
  void testPlanSplitsDenseCellsAndLeavesEmptyOnesOut() {
    // a dense spot (Oslo) and a light one (Tromsø), weights per z14 tile
    int layer = 14;
    int x = Cells.tileX(10.7522, layer), y = Cells.tileY(59.911, layer);
    long oslo = Cells.tileId(layer, x, y), oslo2 = Cells.tileId(layer, x + 1, y);
    long tromso = Cells.tileIdAt(1_895_510, 6_964_890, layer);
    long[] ids = {oslo, oslo2, tromso};
    java.util.Arrays.sort(ids);
    long[] weight = new long[3];
    for (int i = 0; i < 3; i++) {
      weight[i] = ids[i] == tromso ? 10 : 60;
    }
    long[] sums = {0, weight[0], weight[0] + weight[1], weight[0] + weight[1] + weight[2]};
    List<Cells.Cell> cells = Cells.plan(ids, sums, layer, 100);
    // oslo's two tiles weigh 120 together: they part, each the biggest cell holding no more than 100
    List<Pmtiles.Entry> entries = new ArrayList<>();
    for (Cells.Cell c : cells) {
      entries.add(new Pmtiles.Entry(c.first(layer), 0, 1, Math.toIntExact(c.runLength(layer))));
    }
    for (long id : ids) {
      Pmtiles.Entry e = find(entries, id);
      assertTrue(e != null, "no shard for " + id);
      var cell = cellOf(e.tileId(), e.runLength(), layer);
      long weightIn = 0;
      for (int i = 0; i < 3; i++) {
        if (ids[i] >= e.tileId() && ids[i] < e.tileId() + e.runLength()) {
          weightIn += weight[i];
        }
      }
      assertTrue(weightIn <= 100 || cell.z() == layer, cell + " weighs " + weightIn);
    }
    assertEquals(3, cells.size());
    // in tile id order, not overlapping
    for (int i = 1; i < entries.size(); i++) {
      assertTrue(entries.get(i).tileId() >= entries.get(i - 1).tileId() + entries.get(i - 1).runLength());
    }
    // nothing for a place with no weight
    assertEquals(null, find(entries, Cells.tileIdAt(0, 0, layer)));
  }

  /** The cell a directory entry stands for: the inverse of {@link Cells.Cell#first} and its run length. */
  private static Cells.Cell cellOf(long first, long runLength, int layerZoom) {
    int z = layerZoom - Long.numberOfTrailingZeros(runLength) / 2;
    var c = com.onthegomap.planetiler.geo.TileCoord
      .hilbertDecode(Cells.base(z) + ((first - Cells.base(layerZoom)) >> (2 * (layerZoom - z))));
    return new Cells.Cell(c.z(), c.x(), c.y());
  }
}
