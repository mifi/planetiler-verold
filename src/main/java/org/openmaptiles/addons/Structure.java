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
 * covers where it is a thick thing drawn as one alone (a hedge, `area=yes` or a multipolygon; see
 * {@link Imaginarium#coversGround}). A power line keeps every node it has, which are its towers; the rest are
 * simplified as any line. And what covers an area: solar panels (see {@link Imaginarium#COVERING}).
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
    if (lined != null && feature.canBeLine()) {
      var line = features.line(LAYER_NAME);
      Imaginarium.stands(lined, feature, line);
      if ("power".equals(lined.key())) {
        line.setPixelTolerance(0).setPixelToleranceAtMaxZoom(0);
      }
      return;
    }
    // (A building is the building layer's: a wall's, or one whose own outline is tagged as its solar panels.)
    if (!feature.canBePolygon() || Imaginarium.isBuilding(feature)) {
      return;
    }
    var covering = lined != null && Imaginarium.coversGround(feature) ? lined :
      Imaginarium.standing(Imaginarium.COVERING, feature);
    if (covering != null) {
      Imaginarium.stands(covering, feature, features.polygon(LAYER_NAME));
    }
  }
}
