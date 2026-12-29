package org.tenshu.country

/**
 * The decoded form of `data/countries.bin`, written by `tools/generate_country_data.py`.
 *
 * Layout (all integers unsigned LEB128 varints, signed ones zigzag first):
 * - `"TCL"`, format version byte, vertex units per degree.
 * - Country count, then each code as two ASCII bytes. [NO_STATE_CODE] is land no state is given
 *   (Bir Tawil, the Siachen Glacier): its points answer null, never a neighbour.
 * - Arc count; per arc a point count and its points as (x, y) deltas. The delta runs on from the
 *   previous arc's last point.
 * - Polygon count; per polygon its country index and ring count; per ring an arc count and signed
 *   arc references (`~i` is arc `i` reversed), each as a delta from the previous reference.
 * - Per country, a name count and the names (length-prefixed UTF-8): Natural Earth's, then the
 *   generator's aliases (search only).
 * - Format 3: a language count and the tags (`en`, `de`, `zh-Hant`, length-prefixed); then per country,
 *   per language, which of its names is that language's, as index + 1 (0: none).
 * - The fold table: pairs of (character, what it folds to).
 *
 * A ring is its arcs joined end to start; consecutive arcs share their junction point, which is
 * kept once. Rings are implicitly closed.
 */
internal class CountryData(
    val unitsPerDegree: Int,
    val codes: List<String>,
    /** Per polygon: the index into [codes]. */
    val polygonCountry: IntArray,
    /** Per polygon: its rings, each as interleaved x, y vertex units (lng, lat). */
    val polygonRings: List<List<IntArray>>,
    /** Per country (parallel to [codes]): every name the dataset gives it. */
    val names: List<List<String>>,
    /** The language tags of [nameByLanguage]'s columns. */
    val languages: List<String>,
    /** Per country (parallel to [codes]), per language: the index into its [names], or -1. */
    val nameByLanguage: List<IntArray>,
    val fold: Map<String, String>,
)

internal const val COUNTRY_DATA_FORMAT_VERSION = 3

/** The code of land no state is given; not ISO 3166. */
internal const val NO_STATE_CODE = "--"

internal fun decodeCountryData(bytes: ByteArray): CountryData {
    val r = Reader(bytes)
    require(r.byte() == 'T'.code && r.byte() == 'C'.code && r.byte() == 'L'.code) { "not a country table" }
    val version = r.byte()
    require(version == COUNTRY_DATA_FORMAT_VERSION) { "country table format $version, expected $COUNTRY_DATA_FORMAT_VERSION" }
    val units = r.varint()
    val codes = List(r.varint()) { charArrayOf(r.byte().toChar(), r.byte().toChar()).concatToString() }

    val arcCount = r.varint()
    val arcs = arrayOfNulls<IntArray>(arcCount)
    var lx = 0
    var ly = 0
    for (a in 0 until arcCount) {
        val n = r.varint()
        val pts = IntArray(n * 2)
        for (i in 0 until n) {
            lx += r.zigzag()
            ly += r.zigzag()
            pts[2 * i] = lx
            pts[2 * i + 1] = ly
        }
        arcs[a] = pts
    }

    val polygonCount = r.varint()
    val polygonCountry = IntArray(polygonCount)
    val polygonRings = ArrayList<List<IntArray>>(polygonCount)
    var lastRef = 0
    val ring = IntList()
    for (p in 0 until polygonCount) {
        polygonCountry[p] = r.varint()
        val rings = ArrayList<IntArray>()
        repeat(r.varint()) {
            ring.clear()
            val refCount = r.varint()
            repeat(refCount) {
                lastRef += r.zigzag()
                val reversed = lastRef < 0
                val arc = arcs[if (reversed) lastRef.inv() else lastRef]!!
                val n = arc.size / 2
                // A closed arc is the whole ring; an open one ends where the next begins.
                val take = if (refCount == 1) n else n - 1
                for (k in 0 until take) {
                    val i = if (reversed) n - 1 - k else k
                    ring.add(arc[2 * i])
                    ring.add(arc[2 * i + 1])
                }
            }
            rings.add(ring.toIntArray())
        }
        polygonRings.add(rings)
    }

    val names = codes.map { List(r.varint()) { r.string() } }
    val languages = List(r.varint()) { r.string() }
    val nameByLanguage = codes.map { IntArray(languages.size) { r.varint() - 1 } }
    val fold = HashMap<String, String>()
    repeat(r.varint()) { fold[r.string()] = r.string() }
    require(r.atEnd()) { "trailing bytes in the country table" }
    return CountryData(units, codes, polygonCountry, polygonRings, names, languages, nameByLanguage, fold)
}

private class Reader(private val b: ByteArray) {
    private var pos = 0
    fun atEnd() = pos == b.size
    fun byte(): Int = b[pos++].toInt() and 0xFF
    fun varint(): Int {
        var shift = 0
        var result = 0L
        while (true) {
            val v = byte()
            result = result or ((v and 0x7F).toLong() shl shift)
            if (v and 0x80 == 0) break
            shift += 7
        }
        return result.toInt()
    }
    fun zigzag(): Int {
        val v = varint()
        return (v ushr 1) xor -(v and 1)
    }
    fun string(): String {
        val n = varint()
        val s = b.decodeToString(pos, pos + n)
        pos += n
        return s
    }
}

internal class IntList {
    private var a = IntArray(64)
    var size = 0
        private set
    fun add(v: Int) {
        if (size == a.size) a = a.copyOf(size * 2)
        a[size++] = v
    }
    operator fun get(i: Int) = a[i]
    fun clear() { size = 0 }
    fun toIntArray(): IntArray = a.copyOf(size)
}
