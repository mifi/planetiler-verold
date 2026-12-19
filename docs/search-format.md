# search.pmtiles, format 2

The static street and address search the app reads by range, built from the planet file by
`org.openmaptiles.search.SearchArchive` (src/main/java/org/openmaptiles/search). This is what a client is written
against. The format number (`Shards.FORMAT`) is in the archive's metadata and at the start of every tile.

Format 2 is phase 2: a **word index** that finds any entry from anywhere by the words of its name, in any order.
It replaces format 1's towns layer, and every layer's packing changed (see **What changed from format 1** at the end),
so a format-1 reader sees no search in a format-2 archive, as the Compatibility rules say it should.

## Compatibility

- `FORMAT` is bumped only for a change a reader of the current format would misread. Readers check it and the layer
  number.
- `folded()` and `words()` (**Names and identity**) are part of the format: keys are computed from them on both sides,
  so any change to either bumps `FORMAT`. The shared corpora `src/test/resources/search/folded.tsv` and `words.tsv` hold
  inputs and what both sides must give.
- New columns are appended after the last one of a tile; readers ignore bytes after the columns they know. In name
  shards and word buckets the entry columns come last, so both grow by appending to them.
- Readers skip entries of a `kind` they do not know, and metadata keys and `layers` they do not know.
- **Where the archive is**: beside the tiles. A client reading tiles at `…/tiles.pmtiles` reads `…/search.pmtiles` in
  the same folder; nothing in the tiles' metadata names it. A 404 means no search, not an error, so tiles can go up
  before their search archive is built.

## Building it

After the tiles, from the same planet file (a step of its own: it reads the file three times, keeps no node map, and
does not need Planetiler's tile build):

```sh
$JAVA_HOME/bin/java -Xmx12g -cp planetiler-openmaptiles-*-with-deps.jar org.openmaptiles.search.SearchArchive \
  --osm-path=planet.osm.pbf --cities=cities500.txt --admin1=admin1CodesASCII.txt --qrank=qrank.csv.gz \
  --output=$P/search.pmtiles --tmpdir=$P/tmp-search --threads=8
```

The inputs besides the planet file, kept in the server's cache and fetched again when they change:

- `cities500.txt`: GeoNames' towns (CC BY 4.0), `download.geonames.org/export/dump/cities500.zip`, unzipped first (the
  cache keeps it zipped, `geonames/cities500.zip`: `unzip cities500.zip`).
- `admin1CodesASCII.txt`: GeoNames' first-level regions (states, provinces, counties; CC BY 4.0; 150 KB, 3,803
  regions), `download.geonames.org/export/dump/admin1CodesASCII.txt`, beside cities500 in the cache (`geonames/`).
  Lines are `CC.code<TAB>name<TAB>asciiname<TAB>geonameId`; a town's region is the line `country.admin1` of its
  cities500 row (columns 8 and 10). 236,862 of cities500's 237,393 towns have one.
- `qrank.csv.gz`: QRank (see **Importance**), `qrank.toolforge.org/download/qrank.csv.gz`, CC0 1.0; 126 MB, 34.4 M
  Wikidata items (version 2026-12-13), rows `Entity,QRank` (`Q243,4152701`): a Wikidata id and its page views over the
  past 52 weeks, most first; items with no views are left out. In the cache as `qrank/qrank.csv.gz`; the build keeps
  only the ids its POIs have.

Passes over the planet file: **pass 1** everything it wants (nodes and ways as before, and the relations of **POI**,
which the file holds after its ways); the **relation members pass** (the outer member ways of the relations pass 1
kept: the ids of their first and middle nodes; it stops at the file's relations); **pass 2** the positions of every
node wanted. Temp disk: the sorts and the ways file, about 25 GB for the planet (Norway 110 MB), more for the word
index's sort (**E**: about 10 GB more); `--tmpdir` is emptied whatever happens, and removed if the build made it;
what a killed build left there is removed at the start. The archive is written as `search.pmtiles.partial` beside
the output and moved into place when whole. Memory: `-Xmx12g` for the first planet build (**E** 6–7 GB at its peak:
the node pass's ids and positions, 4 GB, and up to three sorts' 512 MiB at once), or `-Xmx8g` with
`--sort-chunk-bytes=268435456`.

Options: `--shard-bytes` (100000, the gzipped size a name or number shard aims at), `--word-bytes` (64000, a word
bucket's gzipped size at most), `--word-most` (2000, the most entries a word lists), `--word-top` (200, the entries a
split bucket keeps for its prefix), `--name-weight` and `--number-weight` (6.5 and 4.2, the gzipped bytes a name record
and an address are planned at, measured on Norway), `--word-plan` (0.5, a word bucket's gzipped size planned as a
share of its raw bytes, measured on Norway with all of cities500, 0.52; 0.33 with Norway's towns only: a listed
entry's raw bytes are its record in the build's keys sort, but the aliases without that key), `--town-alternates-population` (15000), `--sort-chunk-bytes` (512 MiB held
in memory per sort), `--threads` (4).

## The archive

PMTiles v3: tile type unknown (0), tile compression gzip, internal compression gzip, clustered. A PMTiles reader
(pmtiles' `getZxy`) hands out a tile already gunzipped. Three layers, each at its own zoom:

|  layer  | number | zoom |                          what a tile is                           |
|---------|--------|------|-------------------------------------------------------------------|
| names   | 1      | 14   | a name shard: one quadtree cell                                   |
| numbers | 2      | 15   | a number shard: one quadtree cell                                 |
| words   | 4, 5   | 9    | numbered: the key list (layer 5), then the word buckets (layer 4) |

(Layer 3, format 1's towns, is gone; its number is not reused.)

The metadata (JSON):

```json
{"name": "search", "imaginarium:search-format": 2, "source": "planet-261116.osm.pbf", "built": "2026-12-18",
 "attribution": "© OpenStreetMap contributors (ODbL); towns and regions: GeoNames (CC BY 4.0)",
 "layers": {"names": {"zoom": 14, "shards": 127}, "numbers": {"zoom": 15, "shards": 298},
            "words": {"zoom": 9, "buckets": 120, "most": 2000, "top": 200}}}
```

### One lookup per shard

The names and numbers layers are density quadtrees: from z0 down, a cell is a shard once its planned size is at most
`--shard-bytes` (or it is at the layer's zoom L); a shard that comes out over 1.25× that is split once more. Cells with
nothing in them have no entry. A cell z/x/y is **one directory entry** at the tile id of its first z(L) descendant, with
`runLength = 4^(L−z)`: the Hilbert curve numbers a cell's descendants at any deeper zoom as one contiguous run. So:

- **The shard at a point** is `getZxy(L, x, y)` of the z(L) tile the point is in; nothing back means nothing there.
- `x = floor((lon + 180) / 360 · 2^z)`, `y = floor((0.5 − ln((1 + s) / (1 − s)) / (4π)) · 2^z)` with
  `s = sin(lat · π / 180)`, both clamped to `[0, 2^z − 1]`, with lon/lat in degrees as stored (multiples of 1e-5).
- Every shard starts with its cell's z/x/y, so a client knows which points the shard it holds already answers for
  (`x, y` of the point at the cell's zoom equal the cell's) and need not ask again. A cell is from 1×1 tile at L to a
  whole region; a "near me" search at a cell's edge reads the neighbouring cell too (nothing is copied across edges).

### Numbered tiles

A layer read by number puts tile `i` at the tile **id** `base(Z) + i`, `base(Z) = (4^Z − 1) / 3`, `0 ≤ i < 4^Z`
(z9: 262,144): read it by that id, or by `getZxy(...tileIdToZxy(base(Z) + i))`. Each is its own entry, run length 1.
The words layer (Z = 9): **tile 0 is the key list**, and **word bucket `b` is tile `1 + b`**, for `b` below the
metadata's `buckets`.

## Encodings

- **u**: unsigned LEB128 varint (7 bits a byte, low first, high bit set on all but the last).
- **s**: signed, zigzag then u (0, −1, 1, −2 … as 0, 1, 2, 3 …).
- **str**: u byte length, then UTF-8.
- **strs** (a list of `m` strings, `m` known from before): each as `u shared`, `u length`, then `length` bytes: the
  string's UTF-8 is the first `shared` bytes of the previous string's UTF-8 (none for the first) followed by those
  bytes. ("Front coding": a sorted list writes only what each adds to the one before. A reader keeps the previous
  string's bytes, not its text, since `shared` may end inside a character.)
- **point**: two s, longitude then latitude, in 1e-5 degrees (about 1.1 m north–south, and east–west at the
  equator), each the difference from the previous point of the same column in the tile (the first from 0, 0).
- **ref point**: two s, the difference from the first point of the ref's own entry.

A tile is written column by column: a field for every entry, then the next field. `n ×` below means once per entry
in entry order. String order everywhere is that of UTF-16 code units (JS's `<`).

## Names and identity

- `folded(text)`: the app's `folded()` (packages/schema/src/names.ts); the build's `Fold.folded`, the same: lower case,
  NFD, marks (`\p{M}`) dropped, ø æ œ ß ł đ ð þ ı ħ ς written o ae oe ss l d d th i h σ (final sigma: Java and JS
  lower-case a capital Σ before punctuation differently). So Thai and Myanmar vowel and tone signs and Japanese
  voicing marks go too, and Hangul is decomposed into jamo, the same on both sides.
- `words(text)`: `folded(text)` split at every run of characters that are apostrophes (`'` `’` `ʼ` `` ` `` `´` `ʻ` `‘`)
  or neither letters (`\p{L}`) nor digits (`\p{N}`), empty parts dropped. ("St. Olavs gate" → st, olavs, gate; "Rue de
  l'Odéon" → rue, de, l, odeon; "Saint-Denis" → saint, denis; "Hawaiʻi" → hawai, i; "瀬田四丁目" → one word.)
- `nameKey(text) = words(text).join(' ')`: **the one identity of a name**, wherever two names are compared as the same:
  an entry's identity, an address's street or place against a name, a ref's number entry, the merge rules, places
  against towns, sorting and dropping duplicates. So "St. Olavs gate" and `addr:street=St Olavs gate` meet, and
  "Biskop Gunnerus’ gate" meets "Biskop Gunnerus gate".

## Entries

Name shards and word buckets hold the same **entries** in the same columns, so one decoder reads both. In both tiles
they are the last thing, so new entry columns are appended at the end of a tile:

```
u regions        regions × (str name, str abbr, u geonameId)  the GeoNames regions of this tile's labels
u labels         labels × (str text, u geonameId, str country)
labels × u region                                       1 + index into regions, 0 none
u types          types × str                             the OSM value an entry is of: residential, square, village …
u n
strs name                                                n names
n × (u kind, u type)
n × (u k, k × str alias)
n × (u k, k × u label)                                   indices into labels, the first the entry's town
n × u numbers                                            how many house numbers it has (0 none): its refs' counts summed
n × (u k, k × point)                                     where it is; points a column of their own; k ≥ 1
n × (u k, k × (ref point, u label, u count))            number refs
n × u importance                                         below; larger first
n × u population                                         a town's or place's population, else 0
```

- **kind**: 0 street, 1 square, 2 place, 3 address name, 4 town, 5 POI, 6 postcode. Name shards hold kinds 0–3; word
  buckets hold all.
  - **street**: named highways (the most important of a name's ways giving its type), as in format 1.
  - **square**: `place=square`, `highway=pedestrian` areas.
  - **place**: OSM places below town (suburb, quarter, neighbourhood, village, hamlet, locality, isolated_dwelling),
    and OSM `place=city|town` that no cities500 town stands for (below).
  - **address name**: a group of addresses no street, square or place of its name and town takes (cabin areas,
    kolonihager, islands, farms; and streets that lie in the next cell).
  - **town**: a GeoNames cities500 town (population 500 or more), type its feature code (PPL, PPLA, PPLC …). Its
    aliases are `asciiname` and, from `--town-alternates-population` (15,000) up, its alternate names; a smaller town
    is keyed by its name and `asciiname` only. Its first label is itself (its name, geonameId and country), so a town
    shows its country and region as every other entry does. City sections (feature code PPLX, 10,844 of them) are
    town entries too, but label nothing else (**Labels**), as are historical, abandoned and destroyed towns.
  - **POI**: a node, way or relation with `name` and `wikidata` that is none of the above; type its first tag of
    `tourism`, `historic`, `natural`, `leisure`, `amenity`, `railway`, `aeroway`, `man_made`, `building`, `boundary`,
    `place` present (`place` last, for islands, islets and the like; a place that is an entry or that a town stands for
    is not a POI); with none of them it is not a POI. Relations: `type=multipolygon` (lakes, parks, museums, islands), and `type=boundary` with
    `boundary=national_park|protected_area`. A relation's point is its `label` member node if it has one, else the
    middle of the bounding box of its outer member ways' first and middle nodes. (Planet **E**, taginfo 2026-12-18:
    140 k multipolygons and at most 80 k such boundaries have `wikidata`, so about 0.2 M POIs. Cost: the relation
    members pass, about 6 min on the planet, like pass 1's 6.7 min and the node pass's 5.7 min, and their nodes'
    ids in pass 2's sorted list.)
  - **postcode**: `addr:postcode` of the addresses (nodes and ways with `addr:housenumber`, with or without a street):
    one entry per `nameKey(postcode)` and country (an address's country is its nearest town's), type `postcode`; its
    name the spelling most of its addresses use, its point the address nearest their mean position, `numbers` how
    many addresses carry it (it has no refs), its label the town nearest that point (it is in word buckets only, whose
    entries have the first label only).
- **A place is one entry, not two**: an OSM place whose `nameKey(name)` equals a cities500 town's within 5 km of it is
  left out (the town stands for it). So Å in Lofoten (a village, in no cities500) is a place; Lillestrøm is a town.
- **Labels**: the first is always the nearest cities500 town that is not a city section (PPLX: "Frydenberg" is a part
  of Oslo, not a town to label Oslo's streets with) nor a historical, abandoned or destroyed one (PPLH, PPLQ, PPLW: 71
  in all), with its geonameId and its country (ISO 3166-1 alpha-2); then
  in a name shard the most common `addr:city` of the entry's addresses, if its nameKey differs; then the nearest OSM
  `place=suburb|village` within 5 km of the entry's first point, if its nameKey differs from both and from the
  entry's name. A label other than a cities500 town has geonameId 0 and its entry's country. A word bucket's entries
  have the first label only, but a street joined across towns (rule 3 of **Entries across shards**) has each of its
  towns, its own first and the others by distance (a town typed that is only a later label is found through the names
  layer, see **Matching**). A tile's labels are distinct by text, geonameId and country; the table may also hold labels only refs
  use.
- **Regions**: a cities500 label's region is its town's GeoNames admin1 region (none where cities500 has no admin1 code
  or the file no such line); other labels have none. `name` is the region's name ("Akershus", "Maine",
  "Île-de-France"), `abbr` its common abbreviation where there is one, else empty: for the US the admin1 code itself
  ("ME", "NY"), for Canada and Australia this table (admin1 code, abbreviation):

  | country |                                          regions                                          |
  |---------|-------------------------------------------------------------------------------------------|
  | CA      | 01 AB, 02 BC, 03 MB, 04 NB, 05 NL, 07 NS, 08 ON, 09 PE, 10 QC, 11 SK, 12 YT, 13 NT, 14 NU |
  | AU      | 01 ACT, 02 NSW, 03 NT, 04 QLD, 05 SA, 06 TAS, 07 VIC, 08 WA                               |

  So a street shows "Storgata, Lillestrøm, Akershus" through its town, and "Main Street, Portland ME" is found.
  Regions are labels, not keys: typing a region narrows what the other words find (and ranks it), and typing "Oslo" or
  "New York", regions that share a name with a town, still finds the town by its own key and as a town typed.

- **Points**: a street's points are its ways' middle nodes, one kept per about 500 m (a 0.005° × 0.003° grid); an area's
  point is the middle of its first node and the node half way round; an address name's, one per group of its
  addresses. The first is the one to show. In a word bucket an entry has its first point only.

- **Aliases**: `alt_name`, `old_name`, `short_name`, `official_name`, `int_name`, `name:en` (each `;`-split), and where
  the name is not in Latin script, `name:*-Latn` and `name:ja_rm`. In a name shard, all of them; in a word bucket, those
  with a key (below) in that bucket, and for an entry that is there for its bucket's **top**, those with a key that
  begins with the bucket key: so a town with 60 alternate names does not carry them into 60 buckets, and every entry
  shows the alias it was found by.

- **Number refs**: one per number entry the entry's addresses are in; each number entry is referred to by exactly one
  ref in a name shard, and by one in the word index. The ref's point is a point in that number entry's cell: the
  entry's own first point where that is in the same number cell (95% of Norway's refs, so most refs are `0, 0`),
  else one of its addresses. `label` is the label whose geonameId the number entry has (the label may be one no entry
  shows); `count` is the number entry's length. The house numbers are the number entry, in the number shard at the
  ref point, whose `nameKey(name)` equals the name entry's and whose geonameId equals the label's.

- **Population**: a town's cities500 population, or where cities500 gives none (30,566 towns, 69 of them a region's
  capital) one by its feature code: PPLC 100,000, PPLA 50,000, PPLA2 10,000, any other 1,000 ("Sandvika", the
  administrative seat of Bærum, PPLA2: 10,000); a place's OSM `population` tag where it is a whole number; else 0.
  It sizes a typed town's reach (**Matching**, 5).

- **Importance** is one number per entry, 0–255, larger first, the same scale for every kind: what orders lists and
  buckets, and what a client ranks by before distance. The builder's formula, which a client need not know:
  `round(10 · log10(1 + P) + 5 · log10(1 + N)) + bonus`, clamped to 0–255, with `N` the entry's `numbers` and `P`: a
  town's population (with the floor above); a place's `population` tag, else 1,000 for a village and 100 for a hamlet, else a tenth of its
  nearest town's population; a POI's QRank divided by 10 where QRank lists its `wikidata` (the Eiffel Tower, 4.15 M
  views a year: 56 before its bonus; the Louvre: 52), else a tenth of its nearest town's population; everything else a
  tenth of its nearest town's population. Bonus: town +10, POI +10, a path type −5 (+10 instead for a path with
  `wikidata`, which the word index keeps).

  QRank (Sascha Brawer, `github.com/brawer/wikidata-qrank`) ranks Wikidata items by their page views over the past 52
  weeks across Wikipedia, Wikivoyage and the other Wikimedia projects. Its data is dedicated to the public domain under
  CC0 1.0 (its site, its data package and its repository's README, read 2026-12-19; the code is MIT), so the build may
  use it with no attribution and no conditions. (Nominatim's `wikimedia-importance.csv.gz` states no licence for its
  data, neither on its announcement page nor in the repository that makes it, whose code is GPL-2.0: not used.)

## Name shard (layer 1)

```
u format (2)   u layer (1)   u z   u x   u y
the entry columns (above)
```

One entry per kind, `nameKey(name)` and nearest cities500 town in a shard, so a name and town can be there as a street
and as a place too. A group of addresses (one number entry) joins the street of its nameKey and town in the shard,
else its square, else its place, else the address entry of that name and town. Sorted by `nameKey(name)`, then name,
kind, the nearest town's geonameId. The names layer holds every street, square, place and address name, also those the
word index leaves out; it is what "where am I" reads, what a search reads about the camera, and the record of every
street in a cell with all its labels and points.

### Entries across shards

A shard holds what lies in its cell, so a street crossing a cell's edge has an entry in each cell, each with the refs
of its own side, and addresses whose street lies in the next cell are an address entry here. A client reading several
name shards (a town's reach; "near me" at a cell's edge) merges what it read, so that the result is what one shard
over all of them would hold:

1. Entries of the same kind, `nameKey(name)` and town (the geonameId of their first label; 0 if none) are one entry:
   their points, aliases and refs together, their numbers summed, their type the most significant of theirs (for a
   street the first in its highway list, motorway … steps; for a place: city, town, suburb, village, quarter,
   neighbourhood, hamlet, isolated_dwelling, locality), so a village merged with a farm or locality of its name stays
   a village.
2. Then each ref of an address entry (nameKey `f`) moves to the street of nameKey `f` and the ref's town (its label's
   geonameId), else the square, else the place; else to the street, square or place of nameKey `f` and
   any town with a point nearest the ref's point if within 1 km; else it stays. An address entry left with no refs is
   gone.
3. Then the streets of one nameKey whose points lie within 500 m of each other, chaining along the street, are one
   entry whatever their towns (rule 1's identity no longer applies across them): their points, aliases and refs
   together, their numbers summed, the most significant type; its name, first point and town those of the part with
   the most numbers (then the most points); its labels its towns, its own first, then the others by their distance from
   its first point. So "Trondheimsveien 426 Oslo" finds the number under the part labelled Kjenn. 500 m, as a street's
   points are one a cell of about 300 m and the middles of long ways (Norway: 2,160 of 116,287 street parts joined; at
   300 m, 1,430, and Trondheimsveien by Oslo stays in three pieces). Same-named streets farther apart stay apart.

Refs stay unique through this: each number entry still has one. The build's test (SearchArchiveMonacoTest) checks
that Monaco in one shard per layer and in many small ones merge to the same entries and house numbers. The word index
holds its entries already merged by this rule over the whole planet.

## Number shard (layer 2)

```
u format (2)   u layer (2)   u z   u x   u y
u n
strs name                          the spelling most of its addresses use
n × u geonameId                    the nearest cities500 town of its addresses (0 if none)
n × u k                            how many numbers
n × k × house number               below
n × k × point                      each address's position (a way's: the middle of its first node and the one half way round)
```

One entry per `nameKey(addr:street or addr:place)` and nearest town per number cell, sorted by nameKey, name,
geonameId; its numbers in natural order (by the number they start with, none first, then the rest as text: 2, 2A, 2B,
10). Addresses with neither `addr:street` nor `addr:place` (Japan's block numbers) are left out, as are relations.

**A house number** is `addr:housenumber` verbatim ("12;14", "12-14", "١٢" and "12 B" as tagged), written as one u `v`
and maybe a str, with `last` (0 at each entry's first number) the number the previous one started with. The number a
house number **starts with** is its longest leading run of ASCII digits 0–9 (other digits, as in "١٢", are not):

- `v = 0`: a str follows, the house number verbatim. For one whose leading run is empty, starts with 0, is longer than
  9 digits, or is a number below `last`. `last` stays.
- `v ≥ 1`: `v − 1 = 2·d + r`. The house number starts with the number `last + d` written in decimal (no leading zero);
  if `r = 1`, a str follows, the rest of it ("A", " B", "-14"); if `r = 0`, there is no rest. `last` becomes `last + d`.

## Word index (layers 5 and 4)

**Keys.** An entry's keys are those of its name and of each alias. The keys of a name `t`:

- each of `words(t)`;
- for two or more words, also the words joined (`words(t).join('')`: "ganghofer straße" → ganghoferstrasse, "Mac Dougal
  Street" → macdougalstreet), so a name written together or apart is found either way;
- for each word of `t` (as split at the other characters) that had apostrophes inside it, also its parts joined
  ("l'Odéon" → l, odeon and lodeon; "O'Brien" → o, brien and obrien), so "lodeon" and "l odeon" both find it (5.7% of
  Paris's street names have one, 0.3% of New York's);
- then in each of these, a run of two or more letters of a script written without spaces (by the Unicode Script
  property: Han, Hiragana, Katakana and ー U+30FC, Thai, Lao, Khmer, Myanmar) is replaced by its two-character pieces,
  each a key: "瀬田四丁目" → 瀬田, 田四, 四丁, 丁目; "JR東日本" → jr, 東日, 日本. So a query matches anywhere in such a
  name, as a word does in a spaced one. Hangul is not among them (Korean spaces its words).

Labels and regions are not keys. `words.tsv` lists names with their words and keys.

**Which entries.** Every entry of the names layer, merged over the planet (see **Entries across shards**), except those
with no house numbers that are paths (type footway, path, steps, cycleway, bridleway, track, service, corridor,
platform) with no `wikidata`, or places of type locality or isolated_dwelling: those are found about the camera and in
a town typed, through the names layer. Plus every town, POI and postcode.

**Lists.** A key lists the entries it is a key of: those with a **whole name** (or alias) for it first, a name `t` with
`words(t).join('') == key`, then the others; each run by importance, then as a bucket's entries are sorted. A key lists
`most` (2000) entries at most; a key with more is **cut** to its first `most`, and its bucket says so.

**Buckets.** Each key is in the bucket of its first characters (Unicode code points): the bucket whose **bucket key**
is the longest of the listed bucket keys that the key begins with. Bucket keys are chosen from `""` down, by size: a
bucket key whose keys' lists all fit in `--word-bytes` (gzipped) is a bucket holding them all. One that does not is
**split**: its children (the bucket key and one more character) with the most bytes become bucket keys of their own,
the largest first, until what is left fits; a split bucket keeps its own key's list, the keys of the children not
taken, and its prefix's **top**: the `top` (200) most important entries over the kept lists (each key's first `most`)
of all keys that begin with its bucket key, wherever they are. The root bucket (`""`) has no top. Every prefix of a
bucket key is a bucket key, so a prefix that is not one has all of its keys in one bucket.

Sizes are planned while choosing: a bucket at its raw bytes × `--word-plan` (0.5). A bucket that comes out over
`--word-bytes` gzipped sheds its children, the largest first, until what stays is planned under it at the ratio this
bucket gzipped at, and is tried again, while it is over and has a child left. A
key's list is never split: a bucket whose own key's list and top alone are over `--word-bytes` stays so, the one case
of a bucket over it (none in Norway with its own towns; `most` bounds it, at about 60 KB for a list of 2,000 streets,
but over 100 KB for 2,000 towns, each with its own label: "de", "la", "san" of cities500's alternate names). A
prefix with many children of few bytes each sheds each as a small bucket of its own: cities500's alternate names in
other scripts give the root thousands of first characters (see **Sizes and reads**: Norway with all of cities500).

So a bucket holds each entry once, with **its name, kind, first point, town label, country and region, importance,
population, house numbers and refs**: what a result shows, ranks by and needs for its house number, with no further
read. Which of a bucket's entries a key lists is not written: the client computes each entry's keys and keeps those
that begin with the bucket key (and are not in a longer bucket key's bucket). An entry can be in several buckets, once
in each of its keys' buckets (Norway: 1.37 keys an entry, so at most that many buckets).

### Key list (layer 5, words tile 0)

```
u format (2)   u layer (5)   u m
strs key                           bucket b's key, b = 0 … m − 1, sorted
```

A client reads it when the search box opens and keeps a map from bucket key to bucket number; a bucket key is
**split** if a longer bucket key begins with it.

### Word bucket (layer 4, words tile 1 + b)

```
u format (2)   u layer (4)   u bucket
u c                                the keys of this bucket that were cut
strs key                           c keys, sorted
c × u total                        how many entries each lists in all
the entry columns (above)
```

Entries are sorted most important first, then by `nameKey(name)`, kind and town as in a name shard.

## Matching (the client's side)

- **Folding and words** as above (`folded()`, `words()`, `nameKey()`); `folded.tsv` and `words.tsv` are what both
  sides are tested against.
- **Abbreviations** are expanded on the query side only (the data spells names out): gt → gate, gata; vn, v → veien,
  vegen; str → straße; st → street, saint; and so on. A word typed short is looked up as each of its long forms.
- **Other scripts.** `name:en`, `int_name` and Latin spellings are aliases, so keys. Transliterating what is typed
  (Latin "moskva" → Cyrillic "москва", "athina" → Greek "αθηνα") is the **client's alone**: a Latin word that matched
  nothing is looked up transliterated too, in one more round trip. The archive stores no transliteration.
- **What is typed** is split by `words()`, and a run of a script without spaces into its pieces, as keys are. **Every
  word is looked up as a key.** A word of ASCII digits, maybe with one letter after them ("12", "12b"), is also a
  **house number candidate**: where the other words find entries without it, it is their house number. So postcodes
  ("0150"; "114 55" and "1012 AB", two words each, their joined form a key too) and numbered street names ("Rue du 4
  Septembre", "Calle 50", "Vei 224") are found as words. The last word is a **prefix** unless a space follows it.
- **Joined words**: every run of two or three words next to each other is also looked up joined ("Karl Johansgate" →
  karljohansgate, a key of "Karl Johans gate"; "rue de lodeon"). A joined run that is a key of an entry stands for its
  words there. Its bucket is mostly one already read for its first word (Norway: no extra bucket in 3,988 name and
  town queries; with the planet's longer bucket keys, sometimes one more, in the same round trip).
- **What is read of what is typed**: its first 100 characters and 8 words (a pasted paragraph reads no more than an
  address).
- **A letter after a number**: a single letter typed apart after a word of digits is part of that house number ("35
  b" as 35b, "17 A" as 17a); where nothing is found so, the words are read apart again ("0150 Å").
- **Countries typed**: a word of the name of a label's country matches it: the client's list of names (English and the
  country's own language's names, "Norway", "Norge", and a few short forms, "USA", "UK"). A country is typed after the
  name, so such a word counts only after the last word the name matched ("Norway House" is the town in Manitoba, not a
  house in Norway).

**A search** (for words typed in any order, the last a prefix):

1. **Read** the bucket of every word and joined run in parallel, house number candidates too (so a postcode is there
   in the first round trip): for a whole word, the bucket of the longest bucket key it begins with; for the prefix,
   the same. One round trip; buckets already held are not read again.
2. **Candidates.** A whole word's entries are those with a key equal to it; complete unless the bucket lists it as cut.
   A prefix's entries are those with a key that begins with it; complete unless one of those keys is cut, or the prefix
   is itself a split bucket key (then they are its bucket's lists plus its top: the most important only).
3. **Filter each complete list, and unite.** A word may match an entry by its label rather than by a key, so no one
   list is sure to hold every result: each complete candidate list (of a word or of a joined run) is filtered by all
   the other words, and the results are united. An entry passes when every other word matches it: is a word of its
   name or of an alias the tile holds, or a key of it (a joined run, a piece), or a word of one of its town labels or of its
   region's name, or its region's `abbr` (the last word: begins one of those); except that one house number candidate
   may match nothing (it is then the entry's house number). Every entry holds its name, aliases, town and region, so
   this needs no further read.
   - A word that matches no entry of any list (alone or in a joined run) is **dropped**: from the filter and from
     ranking (a house number candidate so is the house number).
   - **No complete list**: the cut lists are filtered the same way and united, and the results are marked
     **incomplete** (4 and 5 may find more).
4. **About the camera**: the name shard of the camera's cell (kept for "where am I"; only that cell, and what is held
   is let go when the search is idle) is matched too, as in format 1, so the nearest of a common name ("Storgata",
   "Main Street") is found though its list was cut. Its entries are matched against all their labels, and a dropped
   word is optional there.
5. **A town typed**, only where a word other than a house number candidate was dropped in 3, every list involved was
   cut, or the united result is empty (not for a house number not found). A town typed is a town, place or postcode
   among the candidates whose whole name is one word typed, or two or three in a row ("new york"). For the two of them
   that rank highest (7), the name shards over each one's **reach** are read (one more round trip) and matched with the
   other words, all their labels counting, a dropped word optional. The reach: the square `±r` about its point, `r =
   clamp(0.018 · √population, 2, 25)` km (Oslo, 1,082,575: 19 km; a village with no population: 2 km; a postcode: 5 km);
   the shards whose cells meet it, the nearest four at most. That is how "Main Street, Springfield" is found where both
   lists were cut, and "Storgata, Lillestrøm" where Lillestrøm is only an entry's `addr:city`. Norway: 11 of 3,990 name
   and town queries need it.
6. **Short queries**: what is typed is one or two characters of a spaced script ("Å", "Y", "Ii"), or one character of a
   script without spaces ("森"; two are a piece, a whole key): only entries whose whole name (or alias) is it, from the
   start of that key's list (whole names come first, so a cut never drops them).
7. **Rank** (starting values, the client's to tune): `importance + 40` if the whole name (or an alias) is what was
   typed (where a word is left over as a house number, only if it is one of the entry's own) `+ 10` if it is so unfolded too (Å before A; lower case compared) `+ 10` if every word matched a whole word
   `+ 20` if a town typed labels it `+ 10` if a region typed is its region `+ 20` if it is within a typed postcode's
   reach. Rank, distance by kind: a street, an address name or a square loses 20 · log10(1 + km) to the camera and
   40 · log10(km / 50) more past 50 km, so its whole name typed (+40, +10, +10) outranks a partial match of equal
   importance at the camera within about 90 km, never past 100; a town, place, POI or postcode loses 10 · log10(1 + km),
   40 at most (reached some 10,000 km off), never as much as its whole name typed gains, so a town or landmark typed
   is found first from anywhere, and of two alike the nearer unless the further is markedly more important. A whole
   match on an alias alone ranks 10 below one on the entry's own name, so a name typed finds its own bearer before a
   town of which it is an alternate name, while a far town found by an alternate name alone still ranks high; a town
   typed adds +20 only to an entry it labels by a word that the entry's own name (or the alias it matched by) did not
   match. Whether a town typed labels an entry is decided by **geonameId** (the
   town's against the entry's labels'), not by label text; for a place typed, by nameKey against labels of geonameId 0
   (an `addr:city`, a suburb). Entries found more than once (two lists, two buckets, a bucket and a shard) are one, by
   kind, `nameKey(name)` and town.
8. **House number**: looked up only where the best result left a house number candidate over, in the best three found
   with numbers, along their refs nearest the camera first (a street joined across towns, rule 3, has every town's):
   the number shard at the ref point (one read), its entry of that nameKey and the ref's label's geonameId, and in it
   the house number as typed in any of them before one only like it (17 for 17A). A house number not found reads
   nothing more.
9. **Bounds**: at most 12 tile reads a search (buckets, name and number shards; the key list is read when the search
   box opens), at most the 6 buckets the client holds, and about 2 towns typed read (5); what was found when they run
   out is marked incomplete (**Sizes and reads**).
10. **"A town would find more"**: where a word typed whole had its list cut and no town was typed, the client says that
    typing a town would find more.

## Sizes and reads

**M** means measured on Norway (this archive's Norway build, re-encoded by the scratch tools in
`/Volumes/SSD/search-6/tools` and, for this revision, `/Volumes/SSD/search-7`), **E** estimated, with the method.

Packing, each step alone against format 1 (gzip -9; **M**, Norway, 237,527 name entries, 2,571,923 house numbers):

|                           step                            |          names           |          numbers          |
|-----------------------------------------------------------|--------------------------|---------------------------|
| format 1                                                  | 4.63 MB                  | 10.12 MB                  |
| front coding (strs)                                       | −3.7% (−0.72 B an entry) | −0.7%                     |
| ref points from the entry's point                         | −5.7% (−1.11 B an entry) |                           |
| house numbers as differences                              |                          | −15.5% (−0.61 B a number) |
| all together, labels with a country (a60de20)             | **4.20 MB, −9.4%**       | **8.48 MB, −16.3%**       |
| + importance (the formula above)                          | +4.4% of that            |                           |
| + regions (their table and a column of labels)            | +0.1%                    |                           |
| + population                                              | +0.1%                    |                           |
| **this revision**                                         | **4.39 MB, −5.2%**       | **8.48 MB, −16.3%**       |
| a table of common words (64 / 256 / 1024, by bytes saved) | −0.5%                    | −0.3%                     |
| longitude in steps of 1e-5°/cos(lat)                      | −1.9%                    | −5.0%                     |

Left out on purpose: the common-word table (gzip already finds "gate", "-veien", "Street" next to each other), and the
cos(lat) step (a gain only at Norway's latitudes: at the planet's 30–55° it is nil in power-of-two steps, and any other
step would break the "multiples of 1e-5" that cell lookups rest on).

Word index (**M**, Norway, 151,812 entries: 109,317 streets (7,173 paths with no numbers left out), 26,959 places
(76,566 localities and isolated dwellings left out), 11,160 address names, 360 squares, 633 towns, 3,383 postcodes; no
POIs, which the Norway data on disk does not have): **3.76 MB in 120 buckets**, 24.8 B an entry; a bucket p50 29.8 KB,
p90 51.4 KB, at most 62.2 KB and 3,254 entries (planned at 0.35 of raw); keys 1.37 an entry; lists p50 1, p99 11,
p99.9 47; the longest "vei" 3,808, "gate" 3,155, "bru" 2,701 over the indexed entries (3,909, 3,187 and 2,787 over all
of the names layer's); those three are cut at 2,000, so 3,664 entries lose a list and 1 loses all of them and is found
through the names layer only. "storgata" lists 70 entries, "karl" 64, "oslo" 5.

The same tools give 3.62 MB for a60de20's text (its 3.06 MB could not be reproduced: they give 3.48 MB before labels
carry their geonameId and a town its own label). This revision adds: regions +4.2% (a bucket's label table is a few
thousand labels), population +0.3%, top entries' aliases +0.3%, apostrophe keys +0.0% (31 of Norway's street names
have one), importance by the formula above instead of the tools' −0.3%. What other parts cost (each measured alone):
refs +10%, the town label +15%, `top` +3%, joined keys +2% in Norway, where a joined key mostly falls in its first
word's bucket (bucket keys of 3 characters at most; on the planet it is more often a copy in a bucket of its own, and
joined keys are 0.2 (Norway) to 1.0 (New York, Paris, São Paulo) of an entry's keys, below); all of an entry's points
instead of the first would be +16%, and all its labels +17%; buckets of 100 KB instead of 64 KB would be 6% smaller in
all (fewer split buckets) but read more a word.

Norway's archive in all: 4.4 (names) + 8.5 (numbers) + 3.8 (words) ≈ **16.6 MB**, from 26.0 MB in format 1 (whose
towns layer, 11.3 MB, was the planet's cities500).

The builder's Norway archive (**M**, with rule 3, with QRank and admin1 and all of cities500, as every build has them;
52 s and 2.7 GB on 4 threads): names 4.08 MB in 127 shards, numbers 8.47 MB in 298 shards, words **35.4 MB in 3,251
buckets** (2,967 planned, 284 more split off when written), 47.9 MB in all. Its word index: 405,124 entries (107,159
streets (2,160 parts joined across towns), 26,807 places, 11,104 address names, 360 squares, 237,393 towns, 18,889 POIs,
3,412 postcodes), 909,269 copies in buckets; 1,906 buckets of a one-character key (1,618 of them under 8 KB: the root's
thousands of first characters from towns' alternate names), a bucket p50 3.4 KB, p90 34 KB; over `--word-bytes` only
where one key's list of 2,000 towns is ("de" 106 KB, "la" 94 KB, "san" 87 KB, "er", "si", "el"; a lower `--word-most`
would bring them under, at the cost of every list). With Norway's 633 towns only: words 4.78 MB in 237 buckets, p50 21.8
KB, at most 42 KB (planned at 0.5, they gzip at 0.33).

Search (**M**: a simulation of steps 1–3 and 6 over Norway's buckets, `/Volumes/SSD/search-7/sim2.mjs`; 4,000 random
entries, and for the rarer cases a sample of each; found / asked):

|                            query                             |               a60de20               |                   this revision                    |
|--------------------------------------------------------------|-------------------------------------|----------------------------------------------------|
| the name                                                     | 3,916 / 4,000 (postcodes not found) | 4,000 / 4,000                                      |
| the name and its town                                        | 2,652 / 3,990                       | **3,990 / 3,990** (11 need step 5)                 |
| the name, its last word half typed                           | 3,654 / 3,744                       | 3,738 / 3,744 (the 6: two letters, both lists cut) |
| the last two words written together ("Formann Hansensvei")   | 0 / 188                             | 187 / 188                                          |
| all words together, and the town ("Langesgate Oslo")         | 478 / 530                           | 530 / 530                                          |
| the name, "12b" and the town                                 | 268 / 398                           | 398 / 398                                          |
| a numbered name ("Vei 224") and its town                     | 30 / 162                            | 162 / 162                                          |
| a postcode; a postcode and its town                          | 0 / 372; 0 / 369                    | 372 / 372; 369 / 369                               |
| a name with an apostrophe, typed apart ("Nergard n Frilset") | 0 / 15                              | 15 / 15                                            |

The builder's archive with all of cities500 (**M**, `/Volumes/SSD/search-8/tools/sim3.mjs`: the same queries read from
its buckets, step 6 included; its own random sample): the name 4,000 / 4,000; with its town 4,000 / 4,000; the last
word half typed 3,570 / 3,741 (two-character prefixes are short queries, step 6, which find whole names only; the rest
are prefixes that are split bucket keys, read as their top only); joined 158 / 158 and 522 / 522; with "12" and "12b"
399 / 399 each; numbered names 318 / 318 and 186 / 186; postcodes 376 / 376 each; apostrophes 2,481 / 2,481 both ways;
towns 400 / 400; POIs 395 / 395; "Å" 9 / 9.

Looking up joined runs only for a word that finds nothing, rather than always, finds 183 of the 188 names written
together: a word such as "hansensvei" matches some other entry ("Daniel Hansensvei"), so it is not "nothing".

Planet (**E**): entries ≈ 21 M streets (24.5 M less ~15% paths) + 1.4 M address names + 4.2 M places (villages,
hamlets, suburbs, quarters, neighbourhoods) + 0.24 M towns + 2–3 M POIs (0.2 M of them relations) + 1–3 M postcodes
≈ **31–34 M**. Keys an entry not in a cut list, from the street names of the samples (keys of each name, joined keys
included, less the words in over 1% of its sample's names): Norway 1.37 (measured: 1.37), Berlin 1.84, Utrecht 1.63,
Kanto 1.30, New York 2.22, Paris 2.61, São Paulo 2.93, Lagos 2.57: **1.7–2.3** over the planet (without joined keys:
1.16, 1.34, 1.33, 1.17, 1.22, 1.62, 1.93, 1.58). Copies of an entry in buckets are fewer than its keys (Norway: 181,776
copies, 1.20 an entry, against 1.37 keys: keys share a bucket), so **1.5–2.0** copies. Bytes a copy: Norway 20.7 (19.9
before regions); a60de20's 14.5 is not what its tools give; longer names elsewhere, fuller label tables: **20–25**.
So **0.9–1.7 GB, about 1.3 GB**, in about 30–60 k buckets (a key list of **E** 50 KB gzipped); with two-character
pieces (below, 60–100 MB): **1.0–1.8 GB, about 1.35 GB**. Names 170–270 MB (+4.6%, as in Norway) and numbers
0.5–0.75 GB after packing (format 1's estimates less the measured gains): **1.7–2.8 GB** in all. If that is too much,
what gives most: one copy fewer of each entry in multi-word languages (joined keys only for names of two words), refs
out of the word index (−10%; then a number takes the name shard at the entry's point first), positions at 1e-4° in
word buckets (**E** −5%).

Two-character pieces (**M** on Kanto's 47,802 street and place names in those scripts, 5.3 characters each; **E** for
the planet): 4.15 keys a name instead of 1.12 words, 3.79 once lists are cut at 2,000 ("丁目" alone lists 14,300 in
Kanto), so about 4 buckets a name instead of 1. The countries that write so (JP, CN, TW, TH, HK, MO, LA, KH, MM) have
0.74 M of the planet's 24.5 M unique streets; with their places and POIs about 1 M entries × 2.7 more copies × 20–30 B
≈ **60–100 MB** more (Thai names are longer than Japanese ones: more pieces each).

Regions (**M**, Norway: its 15 counties of 2024, all 633 towns with one): names +0.1%, words +4.2% (+0.15 MB); planet
**E** +4% of the word index, about +50 MB (in the estimate above), and a few MB in names.

**At most 12 tile reads a search** (after the header, root directory and key list; held tiles are not read again): a
search that would read more stops there and its results are marked incomplete. The client enforces it. Tiles are at most
64 KB (a word bucket; a few lists of 2,000 towns, 107 KB) or about 125 KB (a name or number shard, 1.25 × `--shard-bytes`),
so no search reads more than about 1.5 MB.

Reads (a round trip is a set of reads made at once; after the header, root directory and the key list (read when the
search box opens), each read once a session; a leaf directory now and then). Worst case: by the cap and the largest
tiles above:

|                                           search                                           |                     reads                     | round trips | bytes (Norway **M**; planet **E** about the same, buckets fuller) |
|--------------------------------------------------------------------------------------------|-----------------------------------------------|-------------|-------------------------------------------------------------------|
| where am I                                                                                 | 1 name shard                                  | 1           | 30–100 KB                                                         |
| a street, a place, a town, a postcode ("Storgata", "Tromsø", "0150")                       | 1 bucket (+ the camera's shard, held)         | 1           | 3–62 KB (Storgata 47, Tromsø 32, 0150 3)                          |
| two to four words ("Storgata Lillestrøm", "Stasjonsmester Frosts gate Askim", "0150 Oslo") | 1 bucket a word                               | 1           | 33–160 KB                                                         |
| … with a house number ("Karl Johans gate 22")                                              | + 1 number shard                              | 2           | 132 KB + 30–65 KB                                                 |
| … where all lists are cut ("Main Street 12, Springfield") or a word is only a later label  | + 1–4 name shards about each of up to 2 towns | 2–3         | + 30–1,000 KB                                                     |

Worst case a search kind (reads, bytes): where am I 1, 125 KB; one word 1 bucket, 107 KB; two to four words their
buckets and joined runs' (four words: 4 + 3 + 2 at most), 9, 600 KB; with a house number, + the number shards of the
refs tried, up to the cap; a town typed, + 4 name shards about each of 2 towns (8, 1 MB), up to the cap; any search 12
reads, about 1.5 MB.

A query word typed letter by letter reads a new bucket only when it passes a bucket key's length (Norway: at most the
third character). Decoding (**M**, Node, the largest Norway bucket as JS objects): about 0.5 KB an entry, so ≤ 1.7 MB a
bucket; a client keeps a few (**E**: six buckets and four name shards, under 15 MB) and lets them go when the picker
closes, as format 1's shards.

## Open questions

- POI importance from QRank seems low for some landmarks: "Oslo lufthavn" gets 37 against a nearby footway's 45, so
  "oslo airport" typed in Oslo lists the footway first. To be tuned on the planet build.

## History

- a60de20 defined format 2; 9ce90f8 revised it after a review, before anything read or wrote it: `nameKey()` as the one
  identity, every word a key, the filter-and-unite matching, regions, relation POIs, QRank, pieces for scripts
  written without spaces, the archive found beside the tiles.
- The builder (`search` branch, from 0718ad4) and the client were then written against it; the "Format:" commits
  since record what they found: a postcode's one label, POIs of type `place`, re-splitting, `--word-plan`, city
  sections labelling nothing, towns' population floor, the merged type, rule 2's kinds, rule 3 (a street joined across
  towns), the cap of 12 reads a search, and the client's matching
  (step 5 also on an empty result, transliteration of a word that matched nothing, the
  whole-name bonus only with the entry's own house number, the camera's cell only, a dropped word optional in
  shards).

## What changed from format 1

- New: the word index (layers 4 and 5, numbered tiles at z9), and entry kinds 4 town, 5 POI and 6 postcode.
- Gone: the towns layer (3) and its metadata (`layers.towns`): towns are entries of the word index.
- Every list of names is **strs** (front-coded); labels carry a country and a region; the points column comes before
  the refs, and a ref's point is the difference from its entry's first point (the entry's point itself where it is in
  the same number cell); house numbers are written as differences; entries carry importance and population.
- Names are compared by `nameKey()`: punctuation and apostrophes split words, as the client already joined them ("St.
  Olavs gate", "Biskop Gunnerus’ gate" now meet "St Olavs gate", "Biskop Gunnerus gate").

