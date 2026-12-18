# search.pmtiles, format 1

The static street and address search the app reads by range, built from the planet file by
`org.openmaptiles.search.SearchArchive` (src/main/java/org/openmaptiles/search). This is what a client is written
against. The format number (`Shards.FORMAT`) is in the archive's metadata and at the start of every shard.

## Compatibility

- `FORMAT` is bumped only for a change a format-1 reader would misread. Readers check it and the layer number.
- New columns are appended after the last one of a shard; readers ignore bytes after the columns they know.
- Readers skip entries of a `kind` they do not know, and metadata keys and `layers` they do not know.
- The tiles' metadata names the archive before it is necessarily built or uploaded: a client handles a missing
  archive (404, or no `imaginarium:search` at all) as no search, not as an error.

## Building it

After the tiles, from the same planet file (a step of its own: it reads the file twice, keeps no node map, and does not
need Planetiler's tile build):

```sh
$JAVA_HOME/bin/java -Xmx8g -cp planetiler-openmaptiles-*-with-deps.jar org.openmaptiles.search.SearchArchive \
  --osm-path=planet.osm.pbf --cities=cities500.txt --output=$P/search.pmtiles --tmpdir=$P/tmp-search --threads=8
```

`cities500.txt` is GeoNames', unzipped first (the server keeps it zipped in its cache, `geonames/cities500.zip`:
`unzip cities500.zip`). Temp disk: the two sorts and the ways file, about 25 GB for the planet (Norway 110 MB);
`--tmpdir` is emptied whatever happens, and removed if the build made it. The tiles name the
archive by its path from theirs: `--imaginarium-search=search.pmtiles` writes `"imaginarium:search": "search.pmtiles"`
into the tiles' metadata, as `--imaginarium-tunnels` does for the tunnel index; both go up in the same dated folder.

Options: `--shard-bytes` (100000, the gzipped size a name or number shard aims at), `--bucket-bytes` (100000, a towns
bucket's gzipped size at most), `--name-weight` and `--number-weight` (6.5 and 4.2,
the gzipped bytes a name record and an address are planned at, measured on Norway), `--town-alternates-population`
(15000), `--sort-chunk-bytes` (512 MiB held in memory per sort), `--threads` (4).

## The archive

PMTiles v3: tile type unknown (0), tile compression gzip, internal compression gzip, clustered. A PMTiles reader
(pmtiles' `getZxy`) hands out a shard already gunzipped. Three layers, each at its own zoom:

|  layer  | zoom |          what a tile is           |
|---------|------|-----------------------------------|
| towns   | 8    | towns bucket `i`: numbered, below |
| names   | 14   | a name shard: one quadtree cell   |
| numbers | 15   | a number shard: one quadtree cell |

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

### Numbered tiles

A layer of buckets read by number (the towns index; phase 2's name index, at a zoom of its own) puts bucket `i` at the
tile **id** `base(Z) + i`, `base(Z) = (4^Z − 1) / 3`, `0 ≤ i < 4^Z` (z8: 65,536 buckets): read it by that id, or by
`getZxy(...tileIdToZxy(base(Z) + i))`. Each is its own entry, run length 1, so bucket `i` exists for `i` below the
metadata's `buckets` and no further.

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
n × u numbers                                            how many house numbers it has (0 none): its refs' counts summed
n × (u k, k × (point, u town, u count))                  number refs; points a column of their own
n × (u k, k × point)                                     where it is; points a column of their own
```

- **Entries** are streets (named highways, the most important of a name's ways giving its type), squares
  (`place=square`, `highway=pedestrian` areas), places below town (suburb, quarter, neighbourhood, village, hamlet,
  locality, isolated_dwelling) and **address names**: groups of addresses no street, square or place of their name and
  town in the shard takes (cabin areas, kolonihager, islands, farms; and streets that lie in the next cell). One entry
  per kind, `folded(name)` and nearest cities500 town in a shard, so a name and town can be there as a street and as a
  place too. A group of addresses (one number entry) joins the street of its folded name and town in the shard, else its
  square, else its place, else the address entry of that name and town. Sorted by `folded(name)`, then name, kind, the
  nearest town's geonameId (string order is UTF-16 code units, JS's `<`).
- **Points**: a street's points are its ways' middle nodes, one kept per about 500 m (a 0.005° × 0.003° grid); an area's
  point is the middle of its first node and the node half way round; an address name's, one per group of its addresses
  (below). The first is the one to show.
- **Labels**: the first is always the nearest cities500 town (with its geonameId); then the most common `addr:city` of
  the entry's addresses, if it folds differently; then the nearest OSM `place=suburb|village` within 5 km of the
  entry's first point, if it folds differently from both and from the entry's name. "Storgata, Lillestrøm" matches whichever of them says Lillestrøm.
- **Aliases**: `alt_name`, `old_name`, `short_name`, `official_name`, `int_name`, `name:en` (each `;`-split), and where
  the name is not in Latin script, `name:*-Latn` and `name:ja_rm`.
- **Number refs**: one per number entry the entry's addresses are in; each number entry is referred to by exactly one
  ref in the whole archive. The ref's point is one of its addresses (so it is in that number cell); `town` indexes the
  label table (its geonameId; the label may be one no entry shows); `count` is the number entry's length. The house
  numbers are the number entry, in the number shard at the point, whose `folded(name)` equals the name entry's and whose
  geonameId equals the label's.

### Entries across shards

A shard holds what lies in its cell, so a street crossing a cell's edge has an entry in each cell, each with the refs
of its own side, and addresses whose street lies in the next cell are an address entry here. A client reading several
name shards (a town's radius; "near me" at a cell's edge) merges what it read, so that the result is what one shard
over all of them would hold:

1. Entries of the same kind, `folded(name)` and town (the geonameId of their first label; 0 if none) are one entry:
   their points, aliases and refs together, their numbers summed.
2. Then each ref of an address entry (name `f`) moves to the street of name `f` and the ref's town (its label's
   geonameId), else the square, else the place; else to the entry of name `f`, of any other kind than address and any
   town, with a point nearest the ref's point if within 1 km; else it stays. An address entry left with no refs is gone.

Refs stay unique through this: each number entry still has one. The build's test (SearchArchiveMonacoTest) checks
that Monaco in one shard per layer and in many small ones merge to the same entries and house numbers.

## Number shard (layer 2)

```
u format (1)   u layer (2)   u z   u x   u y
u n
n × str name                       the spelling most of its addresses use
n × u geonameId                    the nearest cities500 town of its addresses (0 if none)
n × u k                            how many numbers
n × k × str number                 addr:housenumber verbatim: "12;14", "12-14", "١٢" and "12 B" as tagged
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
largest first. Buckets are at most `--bucket-bytes`, a town's data repeated in each bucket it has a key in. The bucket
for a key is the last whose `first` key (metadata) is ≤ it, and holds all of that key's towns: a key is never split
across buckets (a key whose towns alone are over `--bucket-bytes` gets a bucket of its own). A prefix's keys may run on
into the next buckets.

## Matching (the client's side)

- **Folding** is the app's `folded()` (packages/schema/src/names.ts); the build uses `Fold.folded`, the same: lower case,
  NFD, marks dropped, ø æ œ ß ł đ ð þ ı ħ ς written o ae oe ss l d d th i h σ (final sigma: Java and JS lower-case a
  capital Σ before punctuation differently). `src/test/resources/search/folded.tsv` is the shared corpus of inputs and
  what both must give. Keys are not stored: a client folds the
  names, aliases and labels it reads, and may also compare them "joined", without spaces or hyphens.
- **Abbreviations** are expanded on the query side only (the data spells names out): gt → gate, gata; vn, v → veien,
  vegen; str → straße; st → street, saint; and so on.
- **"street number, town"**: the towns bucket for the town → its position → the name shards over its radius → entries
  matching the street, those labelled with the town first → the number refs → the number.

