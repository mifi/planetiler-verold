package org.openmaptiles.addons;

import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.reader.SourceFeature;
import org.openmaptiles.Layer;
import org.openmaptiles.OpenMapTilesProfile;
import org.openmaptiles.util.Imaginarium;

/**
 * Imaginarium: the `structure` layer, what stands along a line, man-made or natural (as Mapbox Streets' layer of that
 * name holds fences, walls, hedges and cliffs): barriers, power lines, rows of trees and cliffs, each by its key as
 * `class` and its value as `subclass` (see {@link Imaginarium#LINED}), at the near zoom only; a line, or the area it
 * covers where it is drawn as one alone (a thick hedge, `area=yes` or a multipolygon). A power line keeps every node it
 * has, which are its towers; the rest are simplified as any line. And what covers an area: solar panels (see
 * {@link Imaginarium#COVERING}).
 */
public class Structure implements Layer, OpenMapTilesProfile.OsmAllProcessor {

  public static final String LAYER_NAME = "structure";

  @Override
  public String name() {
    return LAYER_NAME;
  }

  @Override
  public void processAllOsm(SourceFeature feature, FeatureCollector features) {
    if (feature.isPoint()) {
      return;
    }
    var lined = Imaginarium.standing(Imaginarium.LINED, feature);
    if (lined != null) {
      var made = feature.canBeLine() ? features.line(LAYER_NAME) : features.polygon(LAYER_NAME);
      Imaginarium.stands(lined, feature, made);
      if ("power".equals(lined.key())) {
        made.setPixelTolerance(0).setPixelToleranceAtMaxZoom(0);
      }
      return;
    }
    // (Not a building tagged as one whole: its panels' own outline is not mapped.)
    var covering = feature.canBePolygon() && !feature.hasTag("building") ?
      Imaginarium.standing(Imaginarium.COVERING, feature) : null;
    if (covering != null) {
      Imaginarium.stands(covering, feature, features.polygon(LAYER_NAME));
    }
  }
}
