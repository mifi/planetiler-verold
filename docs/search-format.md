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
- New columns are appended after the last one of a tile; readers ignore bytes after the columns they know.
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
`unzip cities500.zip`). Temp disk: the sorts and the ways file, about 25 GB for the planet (Norway 110 MB), more for
the word index's sort (**E**: about 10 GB more); `--tmpdir` is emptied whatever happens, and removed if the build made
it. The tiles name the archive by its path from theirs: `--imaginarium-search=search.pmtiles` writes
`"imaginarium:search": "search.pmtiles"` into the tiles' metadata, as `--imaginarium-tunnels` does for the tunnel
index; both go up in the same dated folder.

Options: `--shard-bytes` (100000, the gzipped size a name or number shard aims at), `--word-bytes` (64000, a word
bucket's gzipped size at most), `--word-most` (2000, the most entries a word lists), `--word-top` (200, the entries a
split bucket keeps for its prefix), `--name-weight` and `--number-weight` (6.5 and 4.2, the gzipped bytes a name record
and an address are planned at, measured on Norway), `--town-alternates-population` (15000), `--sort-chunk-bytes`
(512 MiB held in memory per sort), `--threads` (4).

## The archive

PMTiles v3: tile type unknown (0), tile compression gzip, internal compression gzip, clustered. A PMTiles reader
(pmtiles' `getZxy`) hands out a tile already gunzipped. Three layers, each at its own zoom:

|  layer  | number | zoom |                     what a tile is                      |
|---------|--------|------|---------------------------------------------------------|
| names   | 1      | 14   | a name shard: one quadtree cell                          |
| numbers | 2      | 15   | a number shard: one quadtree cell                        |
| words   | 4, 5   | 9    | numbered: the key list (layer 5), then the word buckets (layer 4) |

(Layer 3, format 1's towns, is gone; its number is not reused.)

The metadata (JSON):

```json
{"name": "search", "imaginarium:search-format": 2, "source": "planet-261116.osm.pbf", "built": "2026-12-18",
 "attribution": "© OpenStreetMap contributors (ODbL); towns: GeoNames (CC BY 4.0)",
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
in entry order.

## Entries

Name shards and word buckets hold the same **entries** in the same columns, so one decoder reads both:

```
u labels         labels × (str text, u geonameId, str country)
u types          types × str                             the OSM value an entry is of: residential, square, village …
u n
strs name                                                n names
n × (u kind, u type)
n × (u k, k × str alias)
n × (u k, k × u label)                                   indices into labels, the first the entry's town
n × u numbers                                            how many house numbers it has (0 none): its refs' counts summed
n × (u k, k × point)                                     where it is; points a column of their own; k ≥ 1
n × (u k, k × (ref point, u label, u count))            number refs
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
    aliases are `asciiname` and, from `--town-alternates-population` (15,000) up, its alternate names. Its one label
    is itself (its name, geonameId and country), so a town shows its country as every other entry does.
  - **POI**: a node or way with `name` and `wikidata` that is none of the above; type its first tag of `tourism`,
    `historic`, `natural`, `leisure`, `amenity`, `railway`, `aeroway`, `man_made`, `building` present.
  - **postcode**: `addr:postcode`: one entry per folded postcode and country; its name the spelling most of its
    addresses use, its point the address nearest their mean position, `numbers` how many addresses carry it, its
    label the most common `addr:city` of them (geonameId 0) after the nearest town.
- **A place is one entry, not two**: an OSM place whose `folded(name)` equals a cities500 town's within 5 km of it is
  left out (the town stands for it). So Å in Lofoten (a village, in no cities500) is a place; Lillestrøm is a town.
- **Labels**: the first is always the nearest cities500 town (its geonameId and its country, ISO 3166-1 alpha-2); then
  in a name shard the most common `addr:city` of the entry's addresses, if it folds differently; then the nearest OSM
  `place=suburb|village` within 5 km of the entry's first point, if it folds differently from both and from the
  entry's name. A label other than a cities500 town has geonameId 0 and its entry's country. A word bucket's entries
  have the first label only (a town typed that is only a later label is found through the names layer, see
  **Matching**). A label table may also hold labels only refs use.
- **Points**: a street's points are its ways' middle nodes, one kept per about 500 m (a 0.005° × 0.003° grid); an area's
  point is the middle of its first node and the node half way round; an address name's, one per group of its
  addresses. The first is the one to show. In a word bucket an entry has its first point only.
- **Aliases**: `alt_name`, `old_name`, `short_name`, `official_name`, `int_name`, `name:en` (each `;`-split), and where
  the name is not in Latin script, `name:*-Latn` and `name:ja_rm`. In a name shard, all of them; in a word bucket, those
  with a key (below) in that bucket, so a town with 60 alternate names does not carry them into 60 buckets.
- **Number refs**: one per number entry the entry's addresses are in; each number entry is referred to by exactly one
  ref in a name shard, and by one in the word index. The ref's point is a point in that number entry's cell: the
  entry's own first point where that is in the same number cell (95% of Norway's refs, so most refs are `0, 0`),
  else one of its addresses. `label` is the label whose geonameId the number entry has (the label may be one no entry
  shows); `count` is the number entry's length. The house numbers are the number entry, in the number shard at the
  ref point, whose `folded(name)` equals the name entry's and whose geonameId equals the label's.

## Name shard (layer 1)

```
u format (2)   u layer (1)   u z   u x   u y
the entry columns (above)
```

One entry per kind, `folded(name)` and nearest cities500 town in a shard, so a name and town can be there as a street
and as a place too. A group of addresses (one number entry) joins the street of its folded name and town in the shard,
else its square, else its place, else the address entry of that name and town. Sorted by `folded(name)`, then name,
kind, the nearest town's geonameId (string order is UTF-16 code units, JS's `<`). The names layer holds every street,
square, place and address name, also those the word index leaves out; it is what "where am I" reads, what a search
reads about the camera, and the record of every street in a cell with all its labels and points.

### Entries across shards

A shard holds what lies in its cell, so a street crossing a cell's edge has an entry in each cell, each with the refs
of its own side, and addresses whose street lies in the next cell are an address entry here. A client reading several
name shards (a town's reach; "near me" at a cell's edge) merges what it read, so that the result is what one shard
over all of them would hold:

1. Entries of the same kind, `folded(name)` and town (the geonameId of their first label; 0 if none) are one entry:
   their points, aliases and refs together, their numbers summed.
2. Then each ref of an address entry (name `f`) moves to the street of name `f` and the ref's town (its label's
   geonameId), else the square, else the place; else to the entry of name `f`, of any other kind than address and any
   town, with a point nearest the ref's point if within 1 km; else it stays. An address entry left with no refs is gone.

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

One entry per `folded(addr:street or addr:place)` and nearest town per number cell, sorted by folded name, name,
geonameId; its numbers in natural order (by the number they start with, none first, then the rest as text: 2, 2A, 2B,
10). Addresses with neither `addr:street` nor `addr:place` (Japan's block numbers) are left out, as are relations.

**A house number** is `addr:housenumber` verbatim ("12;14", "12-14", "١٢" and "12 B" as tagged), written as one u `v`
and maybe a str, with `last` (0 at each entry's first number) the number the previous one started with:

- `v = 0`: a str follows, the house number verbatim. For one that does not start with a digit 1–9, starts with more
  than 9 digits, or starts with a number below `last`. `last` stays.
- `v ≥ 1`: `v − 1 = 2·d + r`. The house number starts with the number `last + d` written in decimal (no leading zero);
  if `r = 1`, a str follows, the rest of it ("A", " B", "-14"); if `r = 0`, there is no rest. `last` becomes `last + d`.

## Word index (layers 5 and 4)

**Keys.** `words(text)`: `folded(text)`, then every `'` `’` `ʼ` `` ` `` `´` removed, then split at every run of
characters that are neither letters (`\p{L}`) nor digits (`\p{N}`), empty parts dropped. ("St. Olavs gate" → st, olavs,
gate; "Biskop Gunnerus’ gate" → biskop, gunnerus, gate; "Saint-Denis" → saint, denis; "瀬田四丁目" → one word.) An
entry's **keys** are the words of its name and of each alias, and for a name or alias of two or more words, also its
words joined ("ganghofer straße" → ganghoferstrasse, "Mac Dougal Street" → macdougalstreet), so a name written
together or apart is found either way. Labels are not keys.

**Which entries.** Every entry of the names layer, merged over the planet (see **Entries across shards**), except those
with no house numbers that are paths (type footway, path, steps, cycleway, bridleway, track, service, corridor,
platform) or places of type locality or isolated_dwelling: those are found about the camera and in a town typed,
through the names layer. Plus every town, POI and postcode.

**Lists.** A key lists the entries it is a key of: those whose whole name (or an alias) is the key first, then the
others, each run most important first. A key lists `most` (2000) entries at most; a key with more is **cut** to its
first `most`, and its bucket says so.

**Buckets.** Each key is in the bucket of its first characters (Unicode code points): the bucket whose **bucket key**
is the longest of the listed bucket keys that the key begins with. Bucket keys are chosen from `""` down, by size: a
bucket key whose keys' lists all fit in `--word-bytes` (gzipped) is a bucket holding them all. One that does not is
**split**: its children (the bucket key and one more character) with the most bytes become bucket keys of their own,
the largest first, until what is left fits; a split bucket keeps its own key's list, the keys of the children not
taken, and its prefix's **top**: the `top` (200) most important entries over all keys that begin with its bucket key,
wherever they are. Every prefix of a bucket key is a bucket key, so a prefix that is not one has all of its keys in
one bucket. (Norway: 120 buckets, keys `""`, `"0"` … `"a"`, `"al"`, `"an"` …, none longer than 3 characters.)

So a bucket holds each entry once, with **its name, kind, first point, town label and country, importance, house
numbers and refs**: what a result shows, ranks by and needs for its house number, with no further read. Which of a
bucket's entries a key lists is not written: the client computes each entry's keys and keeps those that begin with
the bucket key (and are not in a longer bucket key's bucket). An entry can be in several buckets, once in each of its
keys' buckets (Norway: 1.39 keys an entry, so at most that many buckets).

### Key list (layer 5, words tile 0)

```
u format (2)   u layer (5)   u m
strs key                           bucket b's key, b = 0 … m − 1, sorted (UTF-16 order)
```

A client reads it once and keeps a map from bucket key to bucket number; a bucket key is **split** if a longer bucket
key begins with it.

### Word bucket (layer 4, words tile 1 + b)

```
u format (2)   u layer (4)   u bucket
the entry columns (above)
n × u importance
u c                                the keys of this bucket that were cut
strs key                           c keys, sorted
c × u total                        how many entries each lists in all
```

Entries are sorted most important first, then by `folded(name)`, kind and town as in a name shard.

**Importance** is one number per entry, larger first, the same scale for every kind: what orders lists and what a
client ranks by before distance. The builder's formula, which a client need not know:
`round(10 · log10(1 + P) + 5 · log10(1 + N)) + bonus`, clamped to 0–255, with `N` the entry's `numbers` and `P` a
town's population; a place's `population` tag, else 1,000 for a village and 100 for a hamlet; for everything else a
tenth of its nearest town's population. Bonus: town +10, POI +10, a path type −5.

## Matching (the client's side)

- **Folding** is the app's `folded()` (packages/schema/src/names.ts); the build uses `Fold.folded`, the same: lower case,
  NFD, marks dropped, ø æ œ ß ł đ ð þ ı ħ ς written o ae oe ss l d d th i h σ (final sigma: Java and JS lower-case a
  capital Σ before punctuation differently). `words()` above is the same in both, built on it. The shared corpus
  `src/test/resources/search/folded.tsv` holds inputs and what both give, `words.tsv` the same for `words()`.
- **Abbreviations** are expanded on the query side only (the data spells names out): gt → gate, gata; vn, v → veien,
  vegen; str → straße; st → street, saint; and so on. A word typed short is looked up as each of its long forms.
- **Other scripts.** `name:en`, `int_name` and Latin spellings are aliases, so keys. Transliterating what is typed
  (Latin "moskva" → Cyrillic "москва", "athina" → Greek "αθηνα") is the **client's alone**: it looks up those words
  too. The archive stores no transliteration.
- **What is typed** is split by `words()`. A word of digits, maybe with a letter ("12", "12b"), is a **house number**
  candidate, and the others are **name words**. The last word is a **prefix** unless a space follows it.

**A search** (for words typed in any order, the last a prefix):

1. **Read** the bucket of each name word in parallel: for a whole word, the bucket of the longest bucket key it begins
   with; for the prefix, the same. One round trip; buckets already held are not read again.
2. **Candidates.** A whole word's entries are those with a key equal to it; complete unless the bucket lists it as cut.
   A prefix's entries are those with a key that begins with it; complete unless one of those keys is cut, or the prefix
   is itself a split bucket key (then they are its bucket's lists plus its top: the most important only).
3. **One complete list is enough.** Every entry holds its name, aliases and town, so the shortest complete candidate
   list is filtered by all the other words: each must be a word of the entry's name, an alias or its town label (the
   last as a prefix). A word that matches nothing might be a town that is only a later label: see 5.
4. **About the camera**: the name shard at the camera (kept for "where am I") is matched too, as in format 1, so the
   nearest of a common name ("Storgata", "Main Street") is found though its list was cut.
5. **A town typed**: where a name word (or two or three in a row: "new york") is the whole name of a town or place
   among the candidates, the name shards over that place's reach (1–4, the town's reach as in format 1) are matched
   with the other words, all their labels counting. That is how "Main Street, Springfield" is found where both lists
   were cut, and "Storgata, Lillestrøm" where Lillestrøm is only an entry's `addr:city`.
6. **Short queries**: what is typed folds to one or two characters ("Å", "Y", "Ii"): only entries whose whole name (or
   alias) is it, from the start of that key's list (whole names come first, so a cut never drops them).
7. **Rank** (starting values, the client's to tune): `importance + 40` if the whole name (or an alias) is what was
   typed `+ 10` if it is so unfolded too (Å before A; lower case compared) `+ 10` if every word matched a whole word
   `+ 20` if a town typed labels it `− 20 · log10(1 + km to the camera)`. Entries found more than once (two buckets, a
   bucket and a shard) are one, by kind, `folded(name)` and town.
8. **House number**: along the refs of the best few found with numbers, nearest the camera first: the number shard at
   the ref point (one read), its entry of that name and the ref's label's geonameId, and the house number in it. A
   house-number word that is no number there may be a **postcode** (a postcode entry of it found): then it narrows
   to what lies within 5 km of that postcode's point.

## Sizes and reads

**M** means measured on Norway (this archive's Norway build, re-encoded by the scratch tools in
`/Volumes/SSD/search-6/tools`), **E** estimated, with the method.

Packing, each step alone against format 1 (gzip -9; **M**, Norway, 237,527 name entries, 2,571,923 house numbers):

| step | names | numbers |
|---|---|---|
| format 1 | 4.63 MB | 10.12 MB |
| front coding (strs) | −3.7% (−0.72 B an entry) | −0.7% |
| ref points from the entry's point | −5.7% (−1.11 B an entry) | |
| house numbers as differences | | −15.5% (−0.61 B a number) |
| all together | **4.21 MB, −9.2%** | **8.46 MB, −16.4%** |
| a table of common words (64 / 256 / 1024, by bytes saved) | −0.5% | −0.3% |
| longitude in steps of 1e-5°/cos(lat) | −1.9% | −5.0% |
| an importance column | +3.4% | |

Left out on purpose: the common-word table (gzip already finds "gate", "-veien", "Street" next to each other), the
cos(lat) step (a gain only at Norway's latitudes: at the planet's 30–55° it is nil in power-of-two steps, and any other
step would break the "multiples of 1e-5" that cell lookups rest on), and an importance column in name shards. The
country added to labels: a few bytes a label table (**E**).

Word index (**M**, Norway, 151,812 entries: 109,317 streets (7,173 paths with no numbers left out), 26,959 places
(76,566 localities and isolated dwellings left out), 11,160 address names, 360 squares, 633 towns, 3,383 postcodes; no
POIs, which the Norway data on disk does not have): **3.06 MB in 120 buckets**, 20.2 B an entry, a bucket p50 24 KB,
p90 42 KB, at most 52 KB and 3,248 entries; keys 1.39 an entry; lists p50 1, p99 11, longest "vei" 3,909, "gate"
3,185, "bru" 2,781 (the three cut at 2,000; 3,875 entries lose a list, 3 lose all of them and are found through the
names layer only). "storgata" lists 70 entries, "karl" 64, "oslo" 5. What its parts cost (each measured alone): refs
+10%, the town label +15%, joined keys +2%, `top` +3%; all of an entry's points instead of the first would be +16%,
and all its labels +17%; buckets of 100 KB instead of 64 KB would be 6% smaller in all (fewer split buckets) but
read more a word.

Norway's archive in all: 4.2 (names) + 8.5 (numbers) + 3.1 (words) ≈ **16 MB**, from 26.0 MB in format 1 (whose towns
layer, 11.3 MB, was the planet's cities500).

Planet (**E**): entries ≈ 21 M streets (24.5 M less ~15% paths) + 1.4 M address names + 4.2 M places (villages,
hamlets, suburbs, quarters, neighbourhoods) + 0.24 M towns + 2–3 M POIs + 1–3 M postcodes ≈ **31–34 M**. Keys an entry
not in a cut list, from the street names of the samples (keys of each name less the words in over 1% of its sample's
names): Norway 1.37 (measured: 1.39), Berlin 1.84, Utrecht 1.63, Kanto 1.30, New York 2.22, Paris 2.61,
São Paulo 2.93, Lagos 2.57: **1.7–2.3** over the planet. Bytes an entry a bucket: Norway 14.5; longer names and fewer
shared labels elsewhere: **15–20**. So **0.8–1.6 GB, about 1.1 GB**, in about 30–60 k buckets (a key list of
**E** 50 KB gzipped). Names 160–260 MB and numbers 0.5–0.75 GB after packing (format 1's estimates less the measured
gains): **1.5–2.6 GB** in all. If that is too much, what gives most: one copy fewer of each entry in multi-word
languages (joined keys only for names of two words), refs out of the word index (−10%; then a number takes the name
shard at the entry's point first), positions at 1e-4° in word buckets (**E** −5%).

Reads (a round trip is a set of reads made at once; after the header, root directory and, for a word search, the key
list, each read once a session; a leaf directory now and then):

| search | reads | round trips | bytes (Norway **M**; planet **E** about the same, buckets fuller) |
|---|---|---|---|
| where am I | 1 name shard | 1 | 30–100 KB |
| a street, a place, a town, a postcode ("Storgata", "Tromsø", "0150") | 1 bucket (+ the camera's shard, held) | 1 | 26–40 KB |
| two to four words ("Storgata Lillestrøm", "Stasjonsmester Frosts gate Askim") | 1 bucket a word | 1 | 74–128 KB |
| … with a house number ("Karl Johans gate 22") | + 1 number shard | 2 | 102 KB + 30–65 KB |
| … where all lists are cut ("Main Street 12, Springfield") or the town is only a later label | + 1–4 name shards about the town | 2–3 | + 30–400 KB |

A query word typed letter by letter reads a new bucket only when it passes a bucket key's length (Norway: at most the
third character). Decoding (**M**, Node, the largest Norway bucket as JS objects): about 0.5 KB an entry, so ≤ 1.7 MB a
bucket; a client keeps a few (**E**: six buckets and four name shards, under 15 MB) and lets them go when the picker
closes, as format 1's shards.

## What changed from format 1

- New: the word index (layers 4 and 5, numbered tiles at z9), and entry kinds 4 town, 5 POI and 6 postcode.
- Gone: the towns layer (3) and its metadata (`layers.towns`): towns are entries of the word index.
- Every list of names is **strs** (front-coded); labels carry a country; the points column comes before the refs, and
  a ref's point is the difference from its entry's first point (the entry's point itself where it is in the same
  number cell); house numbers are written as differences.
- Keys are `words()`: punctuation splits words and apostrophes go, as the client already joined them ("St. Olavs
  gate", "Biskop Gunnerus’ gate" now meet "St Olavs gate", "Biskop Gunnerus gate").
