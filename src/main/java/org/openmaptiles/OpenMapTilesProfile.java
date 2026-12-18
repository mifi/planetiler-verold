package org.openmaptiles;

import static com.onthegomap.planetiler.geo.GeoUtils.EMPTY_LINE;
import static com.onthegomap.planetiler.geo.GeoUtils.EMPTY_POINT;
import static com.onthegomap.planetiler.geo.GeoUtils.EMPTY_POLYGON;

import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.ForwardingProfile;
import com.onthegomap.planetiler.Planetiler;
import com.onthegomap.planetiler.Profile;
import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.config.PlanetilerConfig;
import com.onthegomap.planetiler.expression.MultiExpression;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.geo.TileCoord;
import com.onthegomap.planetiler.reader.SimpleFeature;
import com.onthegomap.planetiler.reader.SourceFeature;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.stats.Stats;
import com.onthegomap.planetiler.util.Translations;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.openmaptiles.addons.ExtraLayers;
import org.openmaptiles.generated.OpenMapTilesSchema;
import org.openmaptiles.generated.Tables;
import org.openmaptiles.layers.Transportation;
import org.openmaptiles.layers.TransportationName;
import org.openmaptiles.util.Imaginarium;
import org.openmaptiles.util.ImaginariumBuildings;
import org.openmaptiles.util.ImaginariumWays;

/**
 * Delegates the logic for generating a map to individual implementations in the {@code layers} package.
 * <p>
 * Layer implementations extend these interfaces to subscribe to elements from different sources:
 * <ul>
 * <li>{@link LakeCenterlineProcessor}</li>
 * <li>{@link NaturalEarthProcessor}</li>
 * <li>{@link OsmWaterPolygonProcessor}</li>
 * <li>{@link OsmAllProcessor} to process every OSM feature</li>
 * <li>{@link OsmRelationPreprocessor} to process every OSM relation during first pass through OSM file</li>
 * <li>A {@link Tables.RowHandler} implementation in {@code Tables.java} to process input features filtered and parsed
 * according to the imposm3 mappings defined in the OpenMapTiles schema. Each element corresponds to a row in the table
 * that imposm3 would have generated, with generated methods for accessing the data that would have been in each
 * column</li>
 * </ul>
 * Layers can also subscribe to notifications when we finished processing an input source by implementing
 * {@link FinishHandler} or post-process features in that layer before rendering the output tile by implementing
 * {@link LayerPostProcessor}.
 */
public class OpenMapTilesProfile extends ForwardingProfile {

  // IDs used in stats and logs for each input source, as well as argument/config file overrides to source locations
  public static final String LAKE_CENTERLINE_SOURCE = "lake_centerlines";
  public static final String WATER_POLYGON_SOURCE = "water_polygons";
  public static final String NATURAL_EARTH_SOURCE = "natural_earth";
  public static final List<String> NATURAL_EARTH_TABLES = List.of(
    "10m/cultural/ne_10m_admin_0_boundary_lines_land",
    "10m/cultural/ne_10m_admin_0_countries",
    "10m/cultural/ne_10m_admin_1_states_provinces",
    "10m/cultural/ne_10m_admin_1_states_provinces_lines",
    "10m/cultural/ne_10m_populated_places",
    "10m/physical/ne_10m_antarctic_ice_shelves_polys",
    "10m/physical/ne_10m_geography_marine_polys",
    "10m/physical/ne_10m_glaciated_areas",
    "10m/physical/ne_10m_lakes",
    "10m/physical/ne_10m_ocean",
    "50m/cultural/ne_50m_admin_0_boundary_lines_land",
    "50m/cultural/ne_50m_urban_areas",
    "50m/physical/ne_50m_antarctic_ice_shelves_polys",
    "50m/physical/ne_50m_glaciated_areas",
    "50m/physical/ne_50m_lakes",
    "50m/physical/ne_50m_ocean",
    "50m/physical/ne_50m_rivers_lake_centerlines",
    "110m/cultural/ne_110m_admin_0_boundary_lines_land",
    "110m/physical/ne_110m_glaciated_areas",
    "110m/physical/ne_110m_lakes",
    "110m/physical/ne_110m_ocean",
    "110m/physical/ne_110m_rivers_lake_centerlines"
  );
  public static final String OSM_SOURCE = "osm";
  /** Index to efficiently find the imposm3 "table row" constructor from an OSM element based on its tags. */
  private final MultiExpression.Index<RowDispatch> osmMappings;
  /** Index variant that filters out any table only used by layers that implement IgnoreWikidata class. */
  private final MultiExpression.Index<Boolean> wikidataMappings;
  /**
   * Imaginarium: the tunnel, bridge and covered ways written beside the tiles, or null (see {@link ImaginariumWays}).
   */
  private final ImaginariumWays imaginariumWays;
  /** Imaginarium: where the parts left away from their buildings are counted (see {@link ImaginariumBuildings}). */
  private final Stats stats;
  /**
   * Imaginarium: the archive of the tunnel index built from this run's ways, by its path from this archive's
   * (`--imaginarium-tunnels`, "tunnels.pmtiles" say), said in the metadata so a reader of these tiles reads that index
   * and no other (the app's docs/own-tiles.md); blank for none.
   */
  private final String imaginariumTunnels;
  /**
   * Imaginarium: the street and address search archive built from the same planet file (`--imaginarium-search`,
   * "search.pmtiles" say, by its path from this archive's; the search package's SearchArchive), said in the metadata as
   * the tunnel index is; blank for none.
   */
  private final String imaginariumSearch;

  public OpenMapTilesProfile(Planetiler runner) {
    this(runner.translations(), runner.config(), runner.stats());
  }

  public OpenMapTilesProfile(Translations translations, PlanetilerConfig config, Stats stats) {
    super(config);
    this.stats = stats;
    imaginariumWays = ImaginariumWays.from(config);
    imaginariumTunnels = config.arguments().getString("imaginarium_tunnels",
      "the tunnel index built from this run's ways, by its path from the output archive's, for the metadata", "");
    imaginariumSearch = config.arguments().getString("imaginarium_search",
      "the search archive built from this run's planet file, by its path from the output archive's, for the metadata",
      "");

    // register release/finish/feature postprocessor/osm relationship handler methods...
    List<Handler> layers = new ArrayList<>();
    Transportation transportationLayer = null;
    TransportationName transportationNameLayer = null;
    var omtLayers = OpenMapTilesSchema.createInstances(translations, config, stats);
    var extraLayers = ExtraLayers.create(translations, config, stats);
    var allLayers = Stream.concat(omtLayers.stream(), extraLayers.stream()).toList();
    for (Layer layer : allLayers) {
      if (caresAboutLayer(layer)) {
        layers.add(layer);
        registerHandler(layer);
        if (layer instanceof TransportationName transportationName) {
          transportationNameLayer = transportationName;
        }
      }
      if (layer instanceof Transportation transportation) {
        transportationLayer = transportation;
      }
    }

    // special-case: transportation_name layer depends on transportation layer
    if (transportationNameLayer != null) {
      transportationNameLayer.needsTransportationLayer(transportationLayer);
      if (!layers.contains(transportationLayer)) {
        layers.add(transportationLayer);
        registerHandler(transportationLayer);
      }
    }

    // register per-source input element handlers
    for (Handler handler : layers) {
      if (handler instanceof NaturalEarthProcessor processor) {
        registerSourceHandler(NATURAL_EARTH_SOURCE,
          (source, features) -> processor.processNaturalEarth(source.getSourceLayer(), source, features));
      }
      if (handler instanceof OsmWaterPolygonProcessor processor) {
        registerSourceHandler(WATER_POLYGON_SOURCE, processor::processOsmWater);
      }
      if (handler instanceof LakeCenterlineProcessor processor) {
        registerSourceHandler(LAKE_CENTERLINE_SOURCE, processor::processLakeCenterline);
      }
      if (handler instanceof OsmAllProcessor processor) {
        registerSourceHandler(OSM_SOURCE, processor::processAllOsm);
      }
    }

    // pre-process layers to build efficient indexes for matching OSM elements based on matching expressions
    // Map from imposm3 table row class to the layers that implement its handler.
    var handlerMap = Tables.generateDispatchMap(layers);
    osmMappings = Tables.MAPPINGS
      .mapResults(constructor -> {
        var handlers = handlerMap.getOrDefault(constructor.rowClass(), List.of()).stream()
          .map(r -> {
            @SuppressWarnings("unchecked") var handler = (Tables.RowHandler<Tables.Row>) r.handler();
            return handler;
          })
          .toList();
        return new RowDispatch(constructor.create(), handlers);
      }).simplify().indexAndWarn();
    wikidataMappings = Tables.MAPPINGS
      .mapResults(constructor -> handlerMap.getOrDefault(constructor.rowClass(), List.of()).stream()
        .anyMatch(handler -> !IgnoreWikidata.class.isAssignableFrom(handler.handlerClass()))
      ).filterResults(b -> b).simplify().index();

    // register a handler for all OSM elements that forwards to imposm3 "table row" handler methods
    // based on efficient pre-processed index
    if (!osmMappings.isEmpty()) {
      registerSourceHandler(OSM_SOURCE, (source, features) -> {
        for (var match : getTableMatches(source)) {
          RowDispatch rowDispatch = match.match();
          var row = rowDispatch.constructor.create(source, match.keys().getFirst());
          for (Tables.RowHandler<Tables.Row> handler : rowDispatch.handlers()) {
            handler.process(row, features);
          }
        }
      });
    }
  }

  /** Each feature as the layers made it, then kept to the zooms Imaginarium reads (see {@link Imaginarium#slimmed}). */
  @Override
  public void processFeature(SourceFeature sourceFeature, FeatureCollector features) {
    super.processFeature(sourceFeature, features);
    if (imaginariumWays != null) {
      imaginariumWays.offer(sourceFeature, features);
    }
    Imaginarium.slimmed(features);
  }

  /** The transportation layer's ways cut where they meet (see {@link Imaginarium#cutAtJunctions}). */
  @Override
  public boolean splitOsmWayAtIntersections(OsmElement.Way way) {
    return Imaginarium.cutAtJunctions(way);
  }

  /** The ways as the layers want them, and the structures' nodes noted (see {@link ImaginariumWays#preprocess}). */
  @Override
  public void preprocessOsmWay(OsmElement.Way way) {
    super.preprocessOsmWay(way);
    if (imaginariumWays != null) {
      imaginariumWays.preprocess(way);
    }
  }

  /** And the structures' ways written in full once the OpenStreetMap source is done. */
  @Override
  public void finish(String sourceName, FeatureCollector.Factory featureCollectors,
    Consumer<FeatureCollector.Feature> next) {
    super.finish(sourceName, featureCollectors, next);
    if (imaginariumWays != null && OSM_SOURCE.equals(sourceName)) {
      imaginariumWays.close();
    }
  }

  /** Only what Imaginarium reads at each zoom (see {@link Imaginarium#kept}, {@link Imaginarium#trimmed}). */
  @Override
  public List<VectorTile.Feature> postProcessLayerFeatures(String layer, int zoom, List<VectorTile.Feature> items)
    throws GeometryException {
    var kept = Imaginarium.kept(layer, zoom, items);
    return kept.isEmpty() ? kept : Imaginarium.trimmed(layer, super.postProcessLayerFeatures(layer, zoom, kept));
  }

  /** And each building whole in the one tile it is at home in (see {@link ImaginariumBuildings#homed}). */
  @Override
  public Map<String, List<VectorTile.Feature>> postProcessTileFeatures(TileCoord tile,
    Map<String, List<VectorTile.Feature>> layers) throws GeometryException {
    var processed = super.postProcessTileFeatures(tile, layers);
    var buildings = processed.get(ImaginariumBuildings.LAYER);
    if (buildings != null && !buildings.isEmpty()) {
      processed.put(ImaginariumBuildings.LAYER, ImaginariumBuildings.homed(tile, buildings, stats));
    }
    return processed;
  }

  /** The archive's metadata field naming its tunnel index (see {@code imaginariumTunnels}). */
  public static final String TUNNELS_METADATA_KEY = "imaginarium:tunnels";
  /** The archive's metadata field naming its search archive (see {@code imaginariumSearch}). */
  public static final String SEARCH_METADATA_KEY = "imaginarium:search";

  /** The archive says its buildings are whole, and which tunnel index and search archive are its own. */
  @Override
  public Map<String, String> extraArchiveMetadata() {
    Map<String, String> metadata = new LinkedHashMap<>();
    metadata.put(ImaginariumBuildings.METADATA_KEY, ImaginariumBuildings.METADATA_VALUE);
    if (!imaginariumTunnels.isBlank()) {
      metadata.put(TUNNELS_METADATA_KEY, imaginariumTunnels);
    }
    if (!imaginariumSearch.isBlank()) {
      metadata.put(SEARCH_METADATA_KEY, imaginariumSearch);
    }
    return metadata;
  }

  /**
   * Imaginarium: the layers' own post-processing, OpenMapTiles', of everything at any zoom, whether written or not: for
   * the tests of what it does at the zooms our tiles have none of.
   */
  public List<VectorTile.Feature> postProcessLayerFeaturesUnkept(String layer, int zoom, List<VectorTile.Feature> items)
    throws GeometryException {
    return super.postProcessLayerFeatures(layer, zoom, items);
  }

  @Override
  public Map<String, List<String>> dependsOnLayer() {
    return Map.of("transportation_name", List.of("transportation"));
  }

  /** Returns the imposm3 table row constructors that match an input element's tags. */
  public List<MultiExpression.Match<RowDispatch>> getTableMatches(SourceFeature input) {
    return osmMappings.getMatchesWithTriggers(input);
  }

  @Override
  public boolean caresAboutWikidataTranslation(OsmElement elem) {
    var tags = elem.tags();
    return switch (elem) {
      case OsmElement.Node ignored -> wikidataMappings.getOrElse(SimpleFeature.create(EMPTY_POINT, tags), false);
      case OsmElement.Way ignored -> wikidataMappings.getOrElse(SimpleFeature.create(EMPTY_POLYGON, tags), false) ||
        wikidataMappings.getOrElse(SimpleFeature.create(EMPTY_LINE, tags), false);
      case OsmElement.Relation ignored -> wikidataMappings.getOrElse(SimpleFeature.create(EMPTY_POLYGON, tags), false);
      default -> false;
    };
  }

  /*
   * Pass-through constants generated from the OpenMapTiles vector schema
   */

  @Override
  public String name() {
    return OpenMapTilesSchema.NAME;
  }

  @Override
  public String description() {
    return OpenMapTilesSchema.DESCRIPTION;
  }

  @Override
  public String attribution() {
    return OpenMapTilesSchema.ATTRIBUTION;
  }

  @Override
  public String version() {
    return OpenMapTilesSchema.VERSION;
  }

  @Override
  public long estimateIntermediateDiskBytes(long osmFileSize) {
    // in late 2021, a 60gb OSM file used 200GB for intermediate storage
    return osmFileSize * 200 / 60;
  }

  @Override
  public long estimateOutputBytes(long osmFileSize) {
    // in late 2021, a 60gb OSM file generated a 100GB output file
    return osmFileSize * 100 / 60;
  }

  @Override
  public long estimateRamRequired(long osmFileSize) {
    // 20gb for a 67gb OSM file is safe, although less might be OK too
    return osmFileSize * 20 / 67;
  }

  /**
   * Layers should implement this interface to subscribe to elements from
   * <a href="https://www.naturalearthdata.com/">natural earth</a>.
   */
  public interface NaturalEarthProcessor {

    /**
     * Process an element from {@code table} in the<a href="https://www.naturalearthdata.com/">natural earth source</a>.
     *
     * @see Profile#processFeature(SourceFeature, FeatureCollector)
     */
    void processNaturalEarth(String table, SourceFeature feature, FeatureCollector features);
  }

  /**
   * Layers should implement this interface to subscribe to elements from
   * <a href="https://github.com/openmaptiles/osm-lakelines">OSM lake centerlines source</a>.
   */
  public interface LakeCenterlineProcessor {

    /**
     * Process an element from the <a href="https://github.com/openmaptiles/osm-lakelines">OSM lake centerlines
     * source</a>
     *
     * @see Profile#processFeature(SourceFeature, FeatureCollector)
     */
    void processLakeCenterline(SourceFeature feature, FeatureCollector features);
  }

  /**
   * Layers should implement this interface to subscribe to elements from
   * <a href="https://osmdata.openstreetmap.de/data/water-polygons.html">OSM water polygons source</a>.
   */
  public interface OsmWaterPolygonProcessor {

    /**
     * Process an element from the <a href="https://osmdata.openstreetmap.de/data/water-polygons.html">OSM water
     * polygons source</a>
     *
     * @see Profile#processFeature(SourceFeature, FeatureCollector)
     */
    void processOsmWater(SourceFeature feature, FeatureCollector features);
  }

  /** Layers should implement this interface to subscribe to every OSM element. */
  public interface OsmAllProcessor {

    /**
     * Process an OSM element during the second pass through the OSM data file.
     *
     * @see Profile#processFeature(SourceFeature, FeatureCollector)
     */
    void processAllOsm(SourceFeature feature, FeatureCollector features);
  }

  /**
   * Layers should implement to indicate they do not need wikidata name translations to avoid downloading more
   * translations than are needed.
   */
  public interface IgnoreWikidata {}

  public record RowDispatch(
    Tables.Constructor constructor,
    List<Tables.RowHandler<Tables.Row>> handlers
  ) {}
}
