# search.pmtiles, format 1

The static street and address search the app reads by range, built from the planet file by
`org.openmaptiles.search.SearchArchive` (src/main/java/org/openmaptiles/search). This is what a client is written
against. A change a reader would misread bumps the format number (`Shards.FORMAT`), which is in the archive's metadata
and at the start of every shard.

## Building it

After the tiles, from the same planet file (a step of its own: it reads the file twice, keeps no node map, and does not
need Planetiler's tile build):

```sh
$JAVA_HOME/bin/java -Xmx8g -cp planetiler-openmaptiles-*-with-deps.jar org.openmaptiles.search.SearchArchive \
  --osm-path=planet.osm.pbf --cities=cities500.txt --output=$P/search.pmtiles --tmpdir=$P/tmp-search --threads=8
```

`cities500.txt` is GeoNames' (the server keeps it zipped in its cache, `geonames/cities500.zip`). The tiles name the
archive by its path from theirs: `--imaginarium-search=search.pmtiles` writes `"imaginarium:search": "search.pmtiles"`
into the tiles' metadata, as `--imaginarium-tunnels` does for the tunnel index; both go up in the same dated folder.

Options: `--shard-bytes` (100000, the gzipped size a shard aims at), `--name-weight` and `--number-weight` (6.5 and 4.2,
the gzipped bytes a name record and an address are planned at, measured on Norway), `--town-alternates-population`
(15000), `--sort-chunk-bytes` (512 MiB held in memory per sort), `--threads` (4).

## The archive

PMTiles v3: tile type unknown (0), tile compression gzip, internal compression gzip, clustered. A PMTiles reader
(pmtiles' `getZxy`) hands out a shard already gunzipped. Three layers, each at its own zoom:

|  layer  | zoom |            what a tile is            |
|---------|------|--------------------------------------|
| towns   | 8    | towns bucket `i` is the tile 8/`i`/0 |
| names   | 14   | a name shard: one quadtree cell      |
| numbers | 15   | a number shard: one quadtree cell    |

The metadata (JSON):

```json
{"name": "search", "imaginarium:search-format": 1, "source": "planet-261116.osm.pbf", "built": "2026-12-18",
 "attribution": "© OpenStreetMap contributors (ODbL); towns: GeoNames (CC BY 4.0)",
 "layers": {"names": {"zoom": 14, "shards": 127}, "numbers": {"zoom": 15, "shards": 298},
            "towns": {"zoom": 8, "buckets": 118, "first": ["'abadan", "...", "zyrianka"]}}}
```

### One lookup per shard

Each layer is a density quadtree: from z0 down, a cell is a shard once its planned size is at most `--shard-bytes`
(or it is at the layer's zoom L); a shard that comes out over 1.25× that is split once more. Cells with nothing in them
have no entry. A cell z/x/y is **one directory entry** at the tile id of its first z(L) descendant, with
`runLength = 4^(L−z)`: the Hilbert curve numbers a cell's descendants at any deeper zoom as one contiguous run. So:

- **The shard at a point** is `getZxy(L, x, y)` of the z(L) tile the point is in; nothing back means nothing there.
- `x = floor((lon + 180) / 360 · 2^z)`, `y = floor((0.5 − ln((1 + s) / (1 − s)) / (4π)) · 2^z)` with
  `s = sin(lat · π / 180)`, both clamped to `[0, 2^z − 1]`, with lon/lat in degrees as stored (multiples of 1e-5).
- Every shard starts with its cell's z/x/y, so a client knows which points the shard it holds already answers for
  (`x, y` of the point at the cell's zoom equal the cell's) and need not ask again. A cell is from 1×1 tile at L to a
  whole region; a "near me" search at a cell's edge reads the neighbouring cell too (nothing is copied across edges).

## Encodings

- **u**: unsigned LEB128 varint (7 bits a byte, low first, high bit set on all but the last).
- **s**: signed, zigzag then u (0, −1, 1, −2 … as 0, 1, 2, 3 …).
- **str**: u byte length, then UTF-8.
- **point**: two s, longitude then latitude, in 1e-5 degrees, each the difference from the previous point of the same
  column in the shard (the first from 0, 0).

A shard is written column by column: a field for every entry, then the next field. `n ×` below means once per entry
in entry order.

## Name shard (layer 1)

```
u format (1)   u layer (1)   u z   u x   u y
u labels         labels × (str text, u geonameId)        the shard's town labels; geonameId 0 if not a cities500 town
u types          types × str                             the OSM value an entry is of: residential, square, village …
u n
n × str name
n × (u kind, u type)                                     kind 0 street, 1 square, 2 place, 3 address name
n × (u k, k × str alias)
n × (u k, k × u label)                                   up to three, indices into labels
n × u numbers                                            how many house numbers it has (0 none)
n × (u k, k × (point, u town))                           number refs; points a column of their own
n × (u k, k × point)                                     where it is; points a column of their own
```

- **Entries** are streets (named highways, the most important of a name's ways giving its type), squares
  (`place=square`, `highway=pedestrian` areas), places below town (suburb, quarter, neighbourhood, village, hamlet,
  locality, isolated_dwelling) and **address names**: names `addr:street`/`addr:place` use where no street of that name
  is near (cabin areas, kolonihager, islands, farms). One entry per name (folded) and nearest cities500 town and kind,
  per shard; the addresses of a name join the street (or square, or place) of that folded name and town, else the
  nearest of that name within 1 km, else make an address name. Sorted by `folded(name)`, then name, kind, town (string
  order is UTF-16 code units, JS's `<`).
- **Points**: a street's points are its ways' middle nodes, one kept per about 500 m (a 0.005° × 0.003° grid); an area's
  point is the middle of its first node and the node half way round; an address name's, one per group of its addresses
  (below). The first is the one to show.
- **Labels**: the first is always the nearest cities500 town (with its geonameId); then the most common `addr:city` of
  the entry's addresses, if it folds differently; then the nearest OSM `place=suburb|village` within 5 km, if it folds
  differently from both and from the entry's name. "Storgata, Lillestrøm" matches whichever of them says Lillestrøm.
- **Aliases**: `alt_name`, `old_name`, `short_name`, `official_name`, `int_name`, `name:en` (each `;`-split), and where
  the name is not in Latin script, `name:*-Latn` and `name:ja_rm`.
- **Number refs**: one per number shard that holds some of the entry's house numbers. The ref's point is one of those
  addresses (so it is in that number cell); `town` indexes the label table (the label's geonameId, maybe a label no
  entry shows). The house numbers are the number entry, in the number shard at the point, whose `folded(name)` equals
  the name entry's and whose geonameId equals the label's.

## Number shard (layer 2)

```
u format (1)   u layer (2)   u z   u x   u y
u n
n × str name                       the spelling most of its addresses use
n × u geonameId                    the nearest cities500 town of its addresses (0 if none)
n × u k                            how many numbers
n × k × str number                 addr:housenumber as tagged
n × k × point                      each address's position (a way's: the middle of its first node and the one half way round)
```

One entry per `folded(addr:street or addr:place)` and nearest town per number cell, sorted by folded name, name,
geonameId; its numbers in natural order (by the number they start with, none first, then the rest as text: 2, 2A, 2B,
10). Addresses with neither `addr:street` nor `addr:place` (Japan's block numbers) are left out, as are relations.

## Towns bucket (layer 3)

```
u format (1)   u layer (3)   u bucket
u t
t × str name   t × str countryCode   t × str admin1Code   t × u population   t × u geonameId   t × point
u k
k × str key                        folded, sorted
k × u town                         index into this bucket's towns
```

Each cities500 town (population 500 or more) under `folded(name)`, `folded(asciiname)` and, for towns of
`--town-alternates-population` (15,000) or more, `folded()` of each of its alternate names; a key's towns by population,
largest first. Buckets are cut at about `--shard-bytes`, a town's data repeated in each bucket it has a key in. The bucket
for a key is the last whose `first` key (metadata) is ≤ it; a prefix's keys may run on into the next buckets.

## Matching (the client's side)

- **Folding** is the app's `folded()` (packages/schema/src/names.ts); the build uses `Fold.folded`, the same: lower case,
  NFD, marks dropped, ø æ œ ß ł đ ð þ ı ħ written o ae oe ss l d d th i h. Keys are not stored: a client folds the
  names, aliases and labels it reads, and may also compare them "joined", without spaces or hyphens.
- **Abbreviations** are expanded on the query side only (the data spells names out): gt → gate, gata; vn, v → veien,
  vegen; str → straße; st → street, saint; and so on.
- **"street number, town"**: the towns bucket for the town → its position → the name shards over its radius → entries
  matching the street, those labelled with the town first → the number refs → the number.

