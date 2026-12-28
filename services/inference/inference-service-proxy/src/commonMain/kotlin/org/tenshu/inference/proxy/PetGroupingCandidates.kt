package org.tenshu.inference.proxy

/**
 * One animal as a cannot-link names it: a photograph and its box in thousandths — the address a
 * `GroupedFace` gives the app, so a "No" the app sends back finds the same template.
 *
 * ⚠ The box, not the face index: an index is a position in a list a re-index may reorder, while the
 * box is what the user was shown.
 */
data class PetEndpoint(
    val filePath: String,
    val leftPerMille: Int,
    val topPerMille: Int,
    val rightPerMille: Int,
    val bottomPerMille: Int,
) : Comparable<PetEndpoint> {
    override fun compareTo(other: PetEndpoint): Int = compareValuesBy(
        this, other,
        { it.filePath }, { it.leftPerMille }, { it.topPerMille }, { it.rightPerMille }, { it.bottomPerMille },
    )

    internal val boxKey: String get() = "$leftPerMille,$topPerMille,$rightPerMille,$bottomPerMille"

    companion object {
        /** A stored box as the app is shown it — `FaceGroupsImplementation`'s rounding, so both sides agree. */
        fun of(filePath: String, box: FaceBox): PetEndpoint = PetEndpoint(
            filePath = filePath,
            leftPerMille = box.left.perMille(),
            topPerMille = box.top.perMille(),
            rightPerMille = box.right.perMille(),
            bottomPerMille = box.bottom.perMille(),
        )

        private fun Float.perMille(): Int = (this * 1000f).toInt().coerceIn(0, 1000)
    }
}

/**
 * *"These two are not the same pet"* (`photos-pets.md` §11.4) — a cannot-link, held as a
 * [FaceRejection] in the pet store's `FaceRejections`, so it inherits that file's custody: never
 * synced, cleared with `pets.log`, dropped with either photograph.
 *
 * ⚠⚠ **The record's `name` is a reserved key**, `\u0001same:<other path>#<l,t,r,b>`, the pair in
 * canonical order (the smaller endpoint is the record's own). A name nobody can type: `rejectPetSuggestion`
 * refuses it from a caller and `petSuggestionRejections` filters it out, or it would reach Photos'
 * suggestions as a pet called `\u0001same:…`.
 * ⚠ Pairs, never "this card": a card's anchor moves as the library grows, and a card-keyed No would ask again.
 */
object PetPairs {
    /** Every name in this namespace is the proxy's, never a person's or a pet's. */
    const val RESERVED_PREFIX: String = "\u0001"

    private const val SAME_PREFIX: String = RESERVED_PREFIX + "same:"

    /** Whether [name] is in the reserved namespace — a caller may neither send nor read one. */
    fun isReserved(name: String): Boolean = name.startsWith(RESERVED_PREFIX)

    /** The record for "[a] and [b] are not the same pet", or `null` for a pair of one. */
    fun record(a: PetEndpoint, b: PetEndpoint): FaceRejection? {
        if (a == b) return null
        val (first, second) = if (a < b) a to b else b to a
        return FaceRejection(
            filePath = first.filePath,
            name = "$SAME_PREFIX${second.filePath}#${second.boxKey}",
            leftPerMille = first.leftPerMille,
            topPerMille = first.topPerMille,
            rightPerMille = first.rightPerMille,
            bottomPerMille = first.bottomPerMille,
        )
    }

    /** The pair a record holds, smaller endpoint first, or `null` when it is not a cannot-link. */
    fun pairOf(record: FaceRejection): Pair<PetEndpoint, PetEndpoint>? {
        val other = otherEndpoint(record) ?: return null
        val own = PetEndpoint(record.filePath, record.leftPerMille, record.topPerMille, record.rightPerMille, record.bottomPerMille)
        return own to other
    }

    /**
     * The endpoint a cannot-link carries inside its key. ⚠ The LAST `#` splits it: a path may hold `#`,
     * a box never does. A malformed key is `null` — ignored as a pair, still dropped with its own path.
     */
    internal fun otherEndpoint(record: FaceRejection): PetEndpoint? {
        if (!record.name.startsWith(SAME_PREFIX)) return null
        val rest = record.name.removePrefix(SAME_PREFIX)
        val split = rest.lastIndexOf('#')
        if (split <= 0) return null
        val box = rest.substring(split + 1).split(',').map { it.toIntOrNull() ?: return null }
        if (box.size != 4 || box.any { it !in 0..1000 }) return null
        return PetEndpoint(rest.substring(0, split), box[0], box[1], box[2], box[3])
    }
}

/**
 * PT-5a's numbers (`photos-pets.md` §11.2). ⚠ [askCut] and [joinMargin] are the §11.3 runs' choice on one
 * household and one device index — not a calibration; [maxCards] and [maxMembers] are UI bounds.
 */
data class PetCandidateRules(
    val askCut: Float,
    val joinMargin: Float,
    val maxCards: Int,
    val maxMembers: Int,
) {
    companion object {
        /**
         * ⚖️ 0.65 / 0.05 (2026-11-21, M7's first half 2026-11-23): the highest cut recovering §11.1's dog,
         * with no cat forming a wrong card; the first wrong join appears at 0.60. ⚠ M7's second half — a
         * new animal across days, hand labels on the device index — is still owed (§11.7).
         */
        val BestGuess = PetCandidateRules(askCut = 0.65f, joinMargin = 0.05f, maxCards = 5, maxMembers = 12)
    }
}

/**
 * *"Are these the same pet?"* (`photos-pets.md` PT-5a, §11.2): the cards worth ASKING about, over what
 * [clusterFaces] (unchanged, at PT-D11's 0.85) leaves out. Pure: no store, no clock, no I/O.
 *
 * 1. **The pool** is every template in no automatic group, minus those on a photograph holding more
 *    than one animal (a name is a label on a PHOTOGRAPH — a Yes there would name both) and minus every
 *    photograph in [namedPaths] (naming changes no template, so an accepted card would come straight back).
 * 2. ⚠⚠ **Joins leave the pool** — load-bearing, not an optimisation (§11.3's M7: without it one tabby
 *    from each littermate forms a card). A template whose best automatic-group centroid is ≥ `askCut` and
 *    at least its best pool neighbour minus `joinMargin` belongs to that group's question, PT-5b's.
 * 3. **Stars, not chains**: the anchor with the most pool neighbours at ≥ `askCut` (ties by path, then
 *    index) takes them all; every member is measured against the anchor, so A~B~C never drags in a C
 *    unlike A.
 * 4. **Never across a recorded No** ([cannotLink]): a neighbour with a No to anyone already on the star
 *    stays in the pool. A card needs two photographs.
 * 5. **Largest first**, at most `maxCards` cards of at most `maxMembers` (the anchor and its nearest).
 *    ⚠ Members past the cap leave the pool with their card: they are that pet, and a second card would ask twice.
 *
 * ⚠⚠ Deterministic over the same input — rows are sorted, every tie is broken by address.
 *
 * @return the cards, each anchor first then by closeness to it; [FaceCluster] because it is scaffolding
 *   of the same kind — never stored, never synced (IN-D5).
 */
fun petGroupingCandidates(
    rows: List<FaceRow>,
    clustering: FaceClustering,
    namedPaths: Set<String>,
    cannotLink: Set<Pair<PetEndpoint, PetEndpoint>>,
    rules: PetCandidateRules = PetCandidateRules.BestGuess,
): List<FaceCluster> {
    val sorted = rows.sortedBy { it.filePath }
    val byPath = sorted.associateBy { it.filePath }
    fun vectorOf(ref: FaceRef): FloatArray = byPath.getValue(ref.filePath).faces[ref.faceIndex].vector
    fun endpointOf(ref: FaceRef): PetEndpoint = PetEndpoint.of(ref.filePath, byPath.getValue(ref.filePath).faces[ref.faceIndex].box)

    // The automatic groups and their centroids — `clusterFaces`' own running centroids, replayed in its order.
    val groups = clusterFaces(sorted, clustering)
    val grouped = groups.flatMapTo(HashSet()) { it.faces }
    val centroids = groups.map { group -> runningCentroid(group.faces.map(::vectorOf)) }

    // Rule 1.
    val pool = sorted.asSequence()
        .filter { row -> row.faces.size == 1 && row.filePath !in namedPaths }
        .map { row -> FaceRef(row.filePath, 0) }
        .filter { it !in grouped }
        .toList()
    if (pool.size < 2) return emptyList()

    val vectors = pool.map(::vectorOf)
    val similarity = Array(pool.size) { FloatArray(pool.size) }
    for (i in pool.indices) {
        for (j in i + 1 until pool.size) {
            val s = dot(vectors[i], vectors[j])
            similarity[i][j] = s
            similarity[j][i] = s
        }
    }

    // Rule 2.
    val joins = HashSet<Int>()
    if (centroids.isNotEmpty()) {
        for (i in pool.indices) {
            val bestGroup = centroids.maxOf { dot(it, vectors[i]) }
            val bestNeighbour = pool.indices.filter { it != i }.maxOfOrNull { similarity[i][it] } ?: Float.NEGATIVE_INFINITY
            if (bestGroup >= rules.askCut && bestGroup >= bestNeighbour - rules.joinMargin) joins += i
        }
    }

    // Rule 4's lookup, in pool indices.
    val endpoints = pool.map(::endpointOf)
    val refused = HashSet<Pair<Int, Int>>()
    if (cannotLink.isNotEmpty()) {
        val indexOf = HashMap<PetEndpoint, MutableList<Int>>()
        endpoints.forEachIndexed { i, endpoint -> indexOf.getOrPut(endpoint) { mutableListOf() } += i }
        for ((a, b) in cannotLink) {
            for (i in indexOf[a].orEmpty()) for (j in indexOf[b].orEmpty()) {
                refused += i to j
                refused += j to i
            }
        }
    }

    // Rule 3: neighbours at the cut, nearest first, ties by address (the pool is in address order).
    val left = pool.indices.filterTo(LinkedHashSet()) { it !in joins }
    val neighbours = pool.indices.associateWith { i ->
        pool.indices.filter { j -> j != i && j in left && similarity[i][j] >= rules.askCut }
            .sortedWith(compareByDescending<Int> { similarity[i][it] }.thenBy { it })
    }

    fun star(anchor: Int): List<Int> {
        val members = mutableListOf(anchor)
        for (candidate in neighbours.getValue(anchor)) {
            if (candidate !in left) continue
            if (members.any { (it to candidate) in refused }) continue
            members += candidate
        }
        return members
    }

    // Rule 5: stars only shrink as the pool does, so the first `maxCards` taken are the largest.
    val cards = mutableListOf<FaceCluster>()
    while (cards.size < rules.maxCards) {
        var best: List<Int>? = null
        for (anchor in left) {
            val candidate = star(anchor)
            if (best == null || candidate.size > best.size) best = candidate
        }
        val chosen = best ?: break
        val refs = chosen.map { pool[it] }
        if (refs.map { it.filePath }.distinct().size < 2) break
        left -= chosen.toSet()
        cards += FaceCluster(refs.take(rules.maxMembers))
    }
    return cards
}

/** `clusterFaces`' centroid of [vectors] absorbed in this order — its own `normalise` and `absorb`. */
private fun runningCentroid(vectors: List<FloatArray>): FloatArray {
    var centroid = normaliseTemplate(vectors.first())
    for (k in 1 until vectors.size) centroid = absorbTemplate(centroid, k + 1, vectors[k])
    return centroid
}

private fun dot(a: FloatArray, b: FloatArray): Float {
    if (a.size != b.size) return -1f
    var sum = 0f
    for (i in a.indices) sum += a[i] * b[i]
    return sum
}
