#!/usr/bin/env python3
"""Builds `:country-lookup`'s bundled border and name table from Natural Earth admin-0.

Usage (from the repo root):

    python3 -I libs/country-lookup/tools/generate_country_data.py            # writes data/countries.bin
    python3 -I libs/country-lookup/tools/generate_country_data.py --stats    # sizes only, writes nothing

The source is pinned by URL and sha256 (SOURCES below); a download whose hash differs is refused.
Stdlib only, so it runs anywhere the repo's other scripts do. The format is read by
`CountryData.kt`; change one, change both, and bump FORMAT_VERSION.

What it does to the borders (photos-places-map.md §3.2, "PS-2's core, as built"):
1. Assigns every feature an ISO 3166-1 alpha-2 code (ISO_A2_EH, else CODE_FOR_UNCODED; a
   feature in neither stops the build). A feature named in DROPPED is kept as land of no state
   (NO_STATE): its borders are land borders, and a point in it answers null, never a neighbour.
2. Snaps every vertex to a 1e-4 degree grid (about 11 m). Neighbours share their input vertices,
   so they snap to the same points: no gap opens between two countries.
3. Cuts every ring into arcs at the points where the set of rings using it changes, so a border
   two countries share is one arc. Each arc is simplified once (Douglas-Peucker, endpoints fixed)
   and stored once: both neighbours see the same line, so simplification opens no gap either.
   Land borders get a fine tolerance (0.001 degree) and coasts a coarse one (0.02 degree): a
   border decides which country, a coast only land or sea, and the lookup forgives the coast with
   its shore distance. A closed ring that would collapse below three points is kept whole.
4. Delta + zigzag + varint codes the arcs; rings are lists of signed arc references.
5. Names: every name of each country's main feature, then the ALIASES (names NE lacks, search
   only), and per language which name is that language's, for `nameIn`.
"""
import argparse
import hashlib
import json
import os
import sys
import unicodedata
import urllib.request

SOURCES = {
    "10m": (
        "https://raw.githubusercontent.com/nvkelso/natural-earth-vector/"
        "f1890d9f152c896d250a77557a5751a93d494776/geojson/ne_10m_admin_0_countries.geojson",
        "239eec57ac17f100a11e2536cffc56752c318b50ae765b0918ff7aab4ce8f255",
    ),
    "50m": (
        "https://raw.githubusercontent.com/nvkelso/natural-earth-vector/"
        "f1890d9f152c896d250a77557a5751a93d494776/geojson/ne_50m_admin_0_countries.geojson",
        "3e458fc036ad0a66411f2c1e6cac49c5d7bfb81cb1123bc513b22511a2b7fdeb",
    ),
}
# The commit above is Natural Earth's tag v5.1.2.

FORMAT_VERSION = 3
QUANT = 10_000  # vertex units per degree

# Features Natural Earth leaves without an ISO_A2_EH ("-99"). Each is assigned the ISO code of
# the state ISO 3166 counts the area under, which is the "ISO point of view". A name in
# DROPPED is an indeterminate area (no state, or several claim it): its points answer null.
CODE_FOR_UNCODED = {
    "Somaliland": "SO",
    "N. Cyprus": "CY",
    "Cyprus U.N. Buffer Zone": "CY",
    "Akrotiri": "GB",
    "Dhekelia": "GB",
    "USNB Guantanamo Bay": "CU",
}
DROPPED = {
    "Siachen Glacier", "Bir Tawil", "Southern Patagonian Ice Field", "Spratly Is.",
    "Scarborough Reef", "Bajo Nuevo Bank", "Serranilla Bank",
}

# The code of an indeterminate area (DROPPED). Not ISO: the lookup reads it as "no state".
NO_STATE = "--"

# Name columns, in the order they are stored, English first. NAME_xx are Natural Earth's translations.
# ⚠ Not SOVEREIGNT: it names a territory after its state, so "United States of America" would
# find Puerto Rico and Guam, which ISO 3166 counts apart.
NAME_FIELDS = ["NAME_LONG", "ADMIN", "NAME_EN", "NAME", "FORMAL_EN", "NAME_ALT", "NAME_CIAWF",
               "NAME_SORT", "BRK_NAME", "GEOUNIT"]
LANG_FIELDS = ["AR", "BN", "DE", "EL", "EN", "ES", "FA", "FR", "HE", "HI", "HU", "ID", "IT", "JA",
               "KO", "NL", "PL", "PT", "RU", "SV", "TR", "UK", "UR", "VI", "ZH", "ZHT"]

# The language tag each name column is stored under, for `nameIn` (format 3). English is NAME_EN.
LANG_TAGS = {"EN": "en", "ZH": "zh", "ZHT": "zh-Hant"}


def lang_tag(field):
    return LANG_TAGS.get(field, field.lower())


# Names people use that Natural Earth does not carry (photos-places-map.md §3.2.6, decided
# 2026-12-15). Search only: `countriesNamed` finds them, `nameIn` never shows one. ⚠ A constituent
# country names its whole state: NE's countries layer has the United Kingdom as one feature, so
# "Wales" finds every photo in the UK, and the badge says so ("in United Kingdom").
# ⚠ An alias NE already gives that country stops the build: the list must not go stale.
ALIASES = {
    "GB": ["UK", "Great Britain", "England", "Scotland", "Wales", "Northern Ireland"],
    "NL": ["Holland"],
    # ⚠ Not "USA": NE's Swedish and other columns already carry it.
    "US": ["America"],
    # ⚠ South only: "Korea" for the country most photos are taken in. North Korea keeps its own names.
    "KR": ["Korea"],
    "MK": ["Macedonia"],
    # ⚠ NE's "Congo" is the Republic (CG) alone; the alias makes the word find both states.
    "CD": ["Congo"],
}

# Characters whose fold is not "drop the combining marks": letters with no decomposition.
SPECIAL_FOLDS = {"ß": "ss", "ẞ": "ss", "æ": "ae", "Æ": "ae", "ø": "o", "Ø": "o", "œ": "oe",
                 "Œ": "oe", "đ": "d", "Đ": "d", "ł": "l", "Ł": "l", "ı": "i", "ħ": "h", "Ħ": "h",
                 "þ": "th", "Þ": "th", "ð": "d", "Ð": "d", "ŧ": "t", "Ŧ": "t", "ŋ": "n", "Ŋ": "n",
                 "ς": "σ"}
FOLD_RANGES = [(0x00C0, 0x024F), (0x0370, 0x03FF), (0x0400, 0x052F), (0x1E00, 0x1EFF),
               (0x1F00, 0x1FFF)]
# ⚠ Only these scripts fold. Folding every character a name holds took the vowel signs off Hindi
# and Bengali names (Togo and Tonga became one word) and the voicing marks off Japanese kana.


def in_fold_ranges(ch):
    return any(lo <= ord(ch) <= hi for lo, hi in FOLD_RANGES)


def fetch(scale, cache_dir):
    url, sha = SOURCES[scale]
    path = os.path.join(cache_dir, f"ne_{scale}_admin_0_countries.geojson")
    if not os.path.exists(path):
        os.makedirs(cache_dir, exist_ok=True)
        print(f"downloading {url}", file=sys.stderr)
        with urllib.request.urlopen(url) as r, open(path + ".part", "wb") as f:
            f.write(r.read())
        os.replace(path + ".part", path)
    got = hashlib.sha256(open(path, "rb").read()).hexdigest()
    if got != sha:
        sys.exit(f"{path}: sha256 {got}, expected {sha}; refusing to build from it")
    return path


def code_for(props):
    code = props["ISO_A2_EH"]
    if code and code != "-99":
        return code
    if props["NAME"] in DROPPED:
        return NO_STATE
    if props["NAME"] in CODE_FOR_UNCODED:
        return CODE_FOR_UNCODED[props["NAME"]]
    sys.exit(f"no ISO code for {props['NAME']!r}: add it to CODE_FOR_UNCODED or DROPPED")


def quantize_ring(ring):
    out = []
    for x, y in ring:
        p = (round(x * QUANT), round(y * QUANT))
        if not out or out[-1] != p:
            out.append(p)
    if len(out) > 1 and out[0] == out[-1]:
        out.pop()
    return out


def perpendicular_sq(p, a, b):
    (px, py), (ax, ay), (bx, by) = p, a, b
    dx, dy = bx - ax, by - ay
    if dx == 0 and dy == 0:
        return (px - ax) ** 2 + (py - ay) ** 2
    cross = (px - ax) * dy - (py - ay) * dx
    return cross * cross / (dx * dx + dy * dy)


def douglas_peucker(points, tol):
    if tol <= 0 or len(points) <= 2:
        return list(points)
    tol_sq = tol * tol
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        i, j = stack.pop()
        best, best_d = -1, tol_sq
        for k in range(i + 1, j):
            d = perpendicular_sq(points[k], points[i], points[j])
            if d > best_d:
                best, best_d = k, d
        if best >= 0:
            keep[best] = True
            stack.append((i, best))
            stack.append((best, j))
    return [p for p, k in zip(points, keep) if k]


def build(path, tol, border_tol):
    features = json.load(open(path, encoding="utf-8"))["features"]
    rings = []        # (polygon index, quantized points)
    polygons = []     # (code, [ring indices])
    dropped = []
    for f in features:
        props = f["properties"]
        code = code_for(props)
        if code == NO_STATE:
            dropped.append(props["NAME"])
        g = f["geometry"]
        parts = g["coordinates"] if g["type"] == "MultiPolygon" else [g["coordinates"]]
        for part in parts:
            ring_ids = []
            for r in part:
                q = quantize_ring(r)
                if len(q) >= 3:
                    ring_ids.append(len(rings))
                    rings.append(q)
            if ring_ids:
                polygons.append((code, ring_ids))

    # Which rings use each point; a point where that set changes along a ring is a junction.
    users = {}
    for ri, ring in enumerate(rings):
        for p in ring:
            users.setdefault(p, set()).add(ri)
    arcs, arc_index = [], {}

    def arc_ref(points, closed):
        # A canonical key: an arc and its reverse are one arc. A closed ring also rotates.
        if closed:
            i = min(range(len(points)), key=lambda k: points[k])
            fwd = points[i:] + points[:i]
            rev = [fwd[0]] + fwd[1:][::-1]
            key, sign = (tuple(fwd), 1) if fwd[1] <= rev[1] else (tuple(rev), -1)
        else:
            fwd, rev = tuple(points), tuple(reversed(points))
            key, sign = (fwd, 1) if fwd <= rev else (rev, -1)
        if key not in arc_index:
            pts = list(key)
            # A land border (an arc more than one ring uses) decides which country a point is in;
            # a coast only decides land or sea, which the lookup's shore distance forgives.
            inner = pts[1:-1] or pts
            shared = all(len(users[p]) > 1 for p in inner)
            arc_tol = border_tol if shared else tol
            if closed:
                simplified = douglas_peucker(pts + [pts[0]], arc_tol)[:-1]
                if len(simplified) < 3:  # a small island or enclave (the Vatican) never collapses
                    simplified = pts
            else:
                simplified = douglas_peucker(pts, arc_tol)
            arc_index[key] = len(arcs)
            arcs.append((simplified, closed))
        idx = arc_index[key]
        return idx if sign > 0 else ~idx

    ring_arcs = []
    for ring in rings:
        n = len(ring)
        cuts = [k for k in range(n)
                if users[ring[k]] != users[ring[k - 1]] or users[ring[k]] != users[ring[(k + 1) % n]]]
        if not cuts:
            ring_arcs.append([arc_ref(ring, True)])
            continue
        refs = []
        for c, start in enumerate(cuts):
            end = cuts[(c + 1) % len(cuts)]
            seg = ring[start:end + 1] if end > start else ring[start:] + ring[:end + 1]
            refs.append(arc_ref(seg, False))
        ring_arcs.append(refs)
    return polygons, rings, ring_arcs, arcs, dropped, features


def zigzag(v):
    return (v << 1) if v >= 0 else ((-v) << 1) - 1


def varint(n, out):
    while n >= 0x80:
        out.append((n & 0x7F) | 0x80)
        n >>= 7
    out.append(n)


def put_str(s, out):
    b = s.encode("utf-8")
    varint(len(b), out)
    out += b


def fold_table(names):
    """Pairs (char, folded) for every letter that folds to something else than its lowercase."""
    chars = set()
    for lo, hi in FOLD_RANGES:
        chars.update(chr(c) for c in range(lo, hi + 1))
    for n in names:
        chars.update(c for c in n if in_fold_ranges(c))
    pairs = {}
    for ch in sorted(chars):
        if ch in SPECIAL_FOLDS:
            pairs[ch] = SPECIAL_FOLDS[ch]
            continue
        base = "".join(c for c in unicodedata.normalize("NFD", ch) if not unicodedata.combining(c))
        base = base.lower()
        if base and base != ch.lower() and len(base) <= 3:
            pairs[ch] = base
    return sorted(pairs.items())


def main_feature(features, code):
    """The feature that is the country [code] names, or None (NO_STATE has none).

    Natively coded (ISO_A2_EH, not CODE_FOR_UNCODED), preferring the one whose own ISO_A2 is the
    code, then the one that is its own sovereign; never a territory carrying its state's code.
    """
    native = [f["properties"] for f in features if f["properties"]["ISO_A2_EH"] == code]
    if not native:
        return None
    for test in (lambda p: p["ISO_A2"] == code, lambda p: p["ADMIN"] == p["SOVEREIGNT"]):
        hit = [p for p in native if test(p)]
        if hit:
            return hit[0]
    return native[0]


def encode(polygons, ring_arcs, arcs, features):
    codes = sorted({c for c, _ in polygons})
    code_index = {c: i for i, c in enumerate(codes)}
    out = bytearray(b"TCL")
    out.append(FORMAT_VERSION)
    varint(QUANT, out)
    varint(len(codes), out)
    for c in codes:
        out += c.encode("ascii")
    # Arcs: point count, then delta-coded points; the delta runs on across arcs.
    varint(len(arcs), out)
    lx = ly = 0
    for pts, _closed in arcs:
        varint(len(pts), out)
        for x, y in pts:
            varint(zigzag(x - lx), out)
            varint(zigzag(y - ly), out)
            lx, ly = x, y
    geometry_end = len(out)
    # Polygons: country, rings; a ring is signed arc references, delta-coded.
    varint(len(polygons), out)
    last = 0
    for code, ring_ids in polygons:
        varint(code_index[code], out)
        varint(len(ring_ids), out)
        for ri in ring_ids:
            refs = ring_arcs[ri]
            varint(len(refs), out)
            for r in refs:
                varint(zigzag(r - last), out)
                last = r
    topology_end = len(out)
    # Names: per country, the names of its main feature only, in any language. ⚠ Not every feature
    # under the code: Akrotiri, Guantanamo Bay, Baikonur and Clipperton carry their state's code, and
    # their names made a search for "Akrotiri" (the Santorini site) find the whole United Kingdom.
    names_by_code = {c: [] for c in codes}
    for code in codes:
        p = main_feature(features, code)
        if p is None:
            continue
        for field in NAME_FIELDS + ["NAME_" + l for l in LANG_FIELDS if l != "EN"]:
            v = p.get(field)
            if isinstance(v, str) and v.strip() and v.strip() not in names_by_code[code]:
                names_by_code[code].append(v.strip())
    # Per country and language, which of its names is that language's (format 3): before the aliases
    # are added, so an alias is never shown as a country's name.
    tags = [lang_tag(l) for l in LANG_FIELDS]
    by_lang = {c: [] for c in codes}
    for code in codes:
        p = main_feature(features, code)
        for l in LANG_FIELDS:
            v = p.get("NAME_" + l) if p else None
            v = v.strip() if isinstance(v, str) else ""
            by_lang[code].append(names_by_code[code].index(v) + 1 if v else 0)
    for code, aliases in sorted(ALIASES.items()):
        if code not in names_by_code:
            sys.exit(f"alias for {code}, which is not in the table")
        for alias in aliases:
            if alias.casefold() in (n.casefold() for n in names_by_code[code]):
                sys.exit(f"{alias!r} is already a name of {code}: drop it from ALIASES")
            names_by_code[code].append(alias)
    for c in codes:
        varint(len(names_by_code[c]), out)
        for n in names_by_code[c]:
            put_str(n, out)
    varint(len(tags), out)
    for t in tags:
        put_str(t, out)
    for c in codes:
        for i in by_lang[c]:
            varint(i, out)
    all_names = [n for ns in names_by_code.values() for n in ns]
    table = fold_table(all_names)
    varint(len(table), out)
    for ch, folded in table:
        put_str(ch, out)
        put_str(folded, out)
    return bytes(out), {
        "countries": len(codes),
        "geometry_bytes": geometry_end,
        "topology_bytes": topology_end - geometry_end,
        "names_bytes": len(out) - topology_end,
        "names": len(all_names),
    }


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    ap = argparse.ArgumentParser()
    ap.add_argument("--scale", default="10m", choices=sorted(SOURCES))
    ap.add_argument("--tolerance-deg", type=float, default=0.02,
                    help="Douglas-Peucker tolerance for coasts, in degrees; 0 keeps every vertex")
    ap.add_argument("--border-tolerance-deg", type=float, default=0.001,
                    help="Douglas-Peucker tolerance for land borders, in degrees")
    ap.add_argument("--cache", default=os.path.join(here, "..", "build", "naturalearth"))
    ap.add_argument("--out", default=os.path.join(here, "..", "data", "countries.bin"))
    ap.add_argument("--stats", action="store_true", help="print sizes, write nothing")
    a = ap.parse_args()
    path = fetch(a.scale, a.cache)
    polygons, rings, ring_arcs, arcs, dropped, features = build(path, a.tolerance_deg * QUANT,
                                                                 a.border_tolerance_deg * QUANT)
    blob, stats = encode(polygons, ring_arcs, arcs, features)
    import zlib
    stats.update(scale=a.scale, tolerance_deg=a.tolerance_deg,
                 border_tolerance_deg=a.border_tolerance_deg, polygons=len(polygons),
                 rings=len(rings), arcs=len(arcs),
                 input_points=sum(len(r) for r in rings),
                 stored_points=sum(len(p) for p, _ in arcs),
                 bytes=len(blob), deflated=len(zlib.compress(blob, 9)),
                 sha256=hashlib.sha256(blob).hexdigest(), dropped=sorted(dropped))
    print(json.dumps(stats, indent=1, ensure_ascii=False))
    if not a.stats:
        os.makedirs(os.path.dirname(a.out), exist_ok=True)
        with open(a.out, "wb") as f:
            f.write(blob)


if __name__ == "__main__":
    main()
