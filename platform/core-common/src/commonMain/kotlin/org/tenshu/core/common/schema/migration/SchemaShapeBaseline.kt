package org.tenshu.core.common.schema.migration

import org.tenshu.core.common.TENSHU_CORE_API_FLOOR
import org.tenshu.core.common.TENSHU_CORE_API_VERSION
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.ConstantSchema
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.hasTrait
import org.tenshu.core.trait.TerminalOperation

/**
 * The **shape baseline** — a pinned record of every composite's positional
 * shape, so reshaping one without bumping its service's version fails loudly at
 * development time instead of garbling a peer's parser
 * (`core-schema-evolution.md` §8.9).
 *
 * ## Why this has to exist
 *
 * Composites serialize **positionally** — no field tags, no count, no version
 * marker (§2 fact 1) — so *any* field added, removed, reordered or
 * required/optional-flipped changes how every older reader decodes the bytes
 * that follow it. No blanket wipe absorbs that: a store at or above the derived
 * core floor migrates rather than being wiped and resynced (House Rule #9), so a
 * reshape shipped without its migration is silent data corruption. This class is
 * what turns it into a refused build.
 *
 * ## Why [SchemaMigrationRegistry.verify] is not already enough
 *
 * That check compares a chain's last frozen `to` against the live schema, which
 * catches "the live schema moved without a new migration step" — but **only for
 * types that already appear in some registered migration**. A type with no
 * snapshot history has nothing to compare against, and that is very nearly
 * every type in the repo (most types appear in no registered chain). The
 * baseline supplies the missing counterpart: a frozen shape for *everything*.
 *
 * ## What it demands
 *
 * A service carries a data version, an API version and an API floor
 * (`core-schema-fence-relaxation.md` §3.1). The baseline pins all three per service and classes
 * every type as `data` or `api` ([SchemaDataClassification]), so a change names the numbers it
 * owes ([Violation.NumbersOwed], the table in [owedBy]):
 *
 * | Observed | Owed |
 * |---|---|
 * | a `data` type reshaped or retired | `version` and `apiVersion` up, `apiFloor` raised to `apiVersion` |
 * | a new `data` type or constant, or a type that became data | `version` and `apiVersion` up |
 * | an `api` type reshaped or retired, a relation retired | `apiVersion` up, `apiFloor` raised to it |
 * | a new `api` type or relation, or a tolerated append | `apiVersion` up |
 * | `version` up and none of the first two rows observed | a failure: `version` must not move |
 *
 * ⚠⚠ The last row is the point of the split. `version` fences every older device in every realm,
 * so moving it over bytes that never leave this device freezes sync for nothing.
 *
 * A migration step is *not* demanded here: `ServiceMigrationChainsReachTheirVersionTest` holds
 * that every `version` has one.
 *
 * The fingerprint is [shapeFingerprint] — the same
 * `(field id, base type id, isOptional)` triple, in declaration order, that
 * [structurallyEquals] already uses for the chain check, so a change this
 * refuses is exactly a change that would move the positional decode plan.
 *
 * ⚠ **Development-time only.** Nothing here runs in production: at runtime a
 * schema's shape simply *is* whatever it is, and a check could only report a
 * problem no user can act on. The enforcement point is a test over the widest
 * available registry.
 */
class SchemaShapeBaseline(
    private val pinned: Map<String, PinnedShape>,
    /** The pinned `@open` lines: each data field typed as a universal base, as [openFieldKey]. */
    private val pinnedOpenFields: Set<String> = emptySet(),
    /** The pinned `@service` lines, by service id ([NO_SERVICE] for `:core`). */
    private val pinnedNumbers: Map<String, ServiceNumbers> = emptyMap(),
    /** The pinned `@relation` lines: property id to the service that owns it. */
    private val pinnedRelations: Map<String, String> = emptyMap(),
) {

    /** A service's three declared numbers (`core-schema-fence-relaxation.md` §3.1). */
    data class ServiceNumbers(val version: Int, val apiVersion: Int, val apiFloor: Int)

    /** What a change to a service's types was, which decides what it owes ([owedBy]). */
    enum class ChangeKind(val label: String) {
        DATA_RESHAPED("stored or synced type reshaped or retired"),
        DATA_ADDED("new synced type"),

        /**
         * A new type declared device-local (`ModuleConfiguration.registerDeviceLocal`) that no
         * other row can contain: no peer can be sent one and no stored row changes shape, so it
         * must not fence anyone.
         */
        LOCAL_ADDED("new device-local stored type"),
        API_RESHAPED("API-only type reshaped or retired"),
        API_ADDED("new API-only type or relation"),
        API_APPENDED("optional parameter appended to a terminal operation"),
    }

    /** One observed change: [what] is a type or relation id, [detail] the shapes when it has them. */
    data class Change(val kind: ChangeKind, val what: String, val detail: String? = null)

    /**
     * One type's pinned state: the shape, plus the version of the service that
     * owns it *at the moment the shape was pinned*. [serviceId] is `null` for a
     * type no module attributes to a service, in which case the version is
     * `:core`'s slot — which is [TENSHU_STORAGE_FORMAT_VERSION] (see
     * `SchemaVersioning.currentVersionVector`).
     */
    data class PinnedShape(
        val serviceId: String?,
        val serviceVersion: Int,
        val shape: String,
        /** Whether the type was stored or synced data when pinned ([SchemaDataClassification]). */
        val dataClass: SchemaDataClassification.DataClass = SchemaDataClassification.DataClass.API,
    )

    /** Why a type failed the baseline. */
    sealed interface Violation {
        val typeId: String

        /**
         * ⚠⚠ The hard one: a service's types changed and its declared numbers do not answer for
         * it, or its data version moved over nothing stored or synced. [owed] says what to do,
         * one line per number. Not answered by regenerating.
         */
        data class NumbersOwed(
            val serviceId: String?,
            val pinned: ServiceNumbers,
            val live: ServiceNumbers,
            val owed: List<String>,
            val changes: List<Change>,
        ) : Violation {
            override val typeId: String get() = serviceId ?: NO_SERVICE
        }

        /**
         * A service's declared numbers differ from its pinned `@service` line, or it has none yet,
         * and nothing is owed: the line needs regenerating.
         */
        data class StaleNumbers(
            val serviceId: String?,
            val pinned: ServiceNumbers?,
            val live: ServiceNumbers,
        ) : Violation {
            override val typeId: String get() = serviceId ?: NO_SERVICE
        }

        /** A relation the baseline has not seen ([isNew]), or a pinned one that is gone. */
        data class RelationChanged(
            override val typeId: String,
            val serviceId: String?,
            val isNew: Boolean,
        ) : Violation

        /**
         * The type's pinned line no longer matches: its shape moved, or its service's data version
         * did. Whether the numbers answer for it is [NumbersOwed]'s business; this only says the
         * line needs regenerating.
         */
        data class StaleBaseline(
            override val typeId: String,
            val serviceId: String?,
            val pinnedVersion: Int,
            val liveVersion: Int,
        ) : Violation

        /**
         * The shape is as pinned, and the type moved between `data` and `api`: something began or
         * stopped storing or syncing it. Nothing is owed yet beyond regenerating, so that the
         * pinned classes stay a true record (`core-schema-fence-relaxation.md` §3.2). [reachedVia]
         * names the edge that makes it data, when it is.
         */
        data class ClassChanged(
            override val typeId: String,
            val pinnedClass: SchemaDataClassification.DataClass,
            val liveClass: SchemaDataClassification.DataClass,
            val reachedVia: String?,
        ) : Violation

        /**
         * A field of a data type is typed as a universal base (`Data`, `Composite`, …), so the
         * schema does not say what it holds, and the pinned list of such fields does not match:
         * [isNew] for one the baseline has not seen, otherwise one that is gone.
         *
         * Every `api` verdict rests on these fields never being written with an API-only type,
         * so a new one is reviewed like a shape change: by its line in the diff.
         */
        data class OpenFieldChanged(
            override val typeId: String,
            val fieldId: String,
            val openTypeId: String,
            val isNew: Boolean,
        ) : Violation

        /**
         * ⚠⚠ The classification cannot be trusted until this is fixed: a `genericData` slot with
         * no bound or a dead entry in it, or a slot's host embedded where the write check does not
         * look. Not answered by regenerating.
         */
        data class SlotUnsound(override val typeId: String, val description: String) : Violation

        /**
         * A live type the baseline has never seen.
         *
         * ⚠⚠ [isConstant] is not decoration — the two cases owe different things. A new
         * **composite** is safe on the wire: nothing older can be handed one, so it is recorded
         * and the baseline regenerated. A new **constant** is the opposite. It joins a family that
         * already exists, so an older peer *can* be sent it on a field it already reads, cannot
         * resolve the id, and throws `UnknownTypeTagException` mid-parse — which reaches the app as
         * a failed read and gets reported as "Control is unreachable". It therefore owes a
         * service-version bump, so the announce refuses the pairing and the schema-skew surface
         * says the true thing instead.
         */
        data class Unpinned(
            override val typeId: String,
            val serviceId: String?,
            val isConstant: Boolean = false,
        ) : Violation

        /**
         * A pinned type the live registry does not know. Only meaningful when
         * [check] runs against a registry that is supposed to hold everything —
         * a narrower registry legitimately knows fewer types, which is why this
         * is reported separately rather than mixed in with the hard failures.
         */
        data class Retired(override val typeId: String) : Violation
    }

    /**
     * Compares [live]'s composites against the pinned shapes.
     *
     * [expectExhaustive] controls whether [Violation.Retired] is reported: pass
     * `true` only from a check whose registry holds every module in the repo.
     * Everything else is registry-width-independent — an absent type is simply
     * not judged.
     */
    fun check(
        live: SchemaRegistry,
        expectExhaustive: Boolean = false,
        /**
         * Data bumps that no pinned line can show, as [dataBumpKey]: a stored value's meaning
         * changed, a merger, a slot's bound. Each is a reviewed statement that something stored
         * or synced did change.
         */
        acknowledgedDataBumps: Set<String> = emptySet(),
        /**
         * Type ids whose class is being **corrected** from `api` to `data`: they were stored or
         * synced all along and the walk has only now been told. Without an entry a type that
         * becomes data owes a data bump, as new synced vocabulary does.
         */
        correctedToData: Set<String> = emptySet(),
    ): List<Violation> {
        // ⚠ [pinnedShapes], the same source [render] uses. They must not drift: a `check` that
        // read only composites would report every pinned constant as [Violation.Retired] on the
        // very first run — the file says one thing and the check looks at another.
        val liveShapes = live.pinnedShapes()
        val classification = SchemaDataClassification.of(live)
        val deviceLocal = SchemaDataClassification.deviceLocal(live)
        fun addedData(typeId: String): ChangeKind =
            if (typeId in deviceLocal) ChangeKind.LOCAL_ADDED else ChangeKind.DATA_ADDED
        val violations = mutableListOf<Violation>()
        val changes = LinkedHashMap<String, MutableList<Change>>()
        fun observe(serviceId: String?, change: Change) {
            changes.getOrPut(serviceId ?: NO_SERVICE) { mutableListOf() } += change
        }

        for ((typeId, liveShape) in liveShapes) {
            val serviceId = live.owningServiceOf(typeId)
            val liveVersion = live.numbersOf(serviceId).version
            val liveClass = classification.classOf(typeId)
            val isData = liveClass == SchemaDataClassification.DataClass.DATA
            val pin = pinned[typeId]

            if (pin == null) {
                violations += Violation.Unpinned(typeId, serviceId, isConstant = liveShape.isConstantShape())
                observe(serviceId, Change(if (isData) addedData(typeId) else ChangeKind.API_ADDED, typeId))
                continue
            }
            if (pin.shape == liveShape) {
                // The pinned version follows the service's even when the type did not move, so
                // the file is a true record of what was current when each line was written.
                if (pin.serviceVersion != liveVersion) {
                    violations += Violation.StaleBaseline(typeId, serviceId, pin.serviceVersion, liveVersion)
                }
                if (pin.dataClass != liveClass) {
                    violations += Violation.ClassChanged(
                        typeId, pin.dataClass, liveClass, classification.reachedVia[typeId],
                    )
                    // A type that became data can now reach another device, if what made it data
                    // is synced: new synced vocabulary.
                    if (isData && typeId !in correctedToData) {
                        observe(serviceId, Change(addedData(typeId), typeId, "was api"))
                    }
                }
                continue
            }

            violations += Violation.StaleBaseline(typeId, serviceId, pin.serviceVersion, liveVersion)
            val kind = when {
                isData || pin.dataClass == SchemaDataClassification.DataClass.DATA -> ChangeKind.DATA_RESHAPED
                live.isToleratedAppend(typeId, pin.shape, liveShape) -> ChangeKind.API_APPENDED
                else -> ChangeKind.API_RESHAPED
            }
            observe(serviceId, Change(kind, typeId, "pinned: ${pin.shape}\n      live:   $liveShape"))
        }

        val liveRelations = live.ownedRelations()
        liveRelations.filterKeys { it !in pinnedRelations }.forEach { (propertyId, owner) ->
            violations += Violation.RelationChanged(propertyId, owner.takeUnless { it == NO_SERVICE }, isNew = true)
            observe(owner, Change(ChangeKind.API_ADDED, propertyId, "relation"))
        }

        if (expectExhaustive) {
            pinned.filterKeys { it !in liveShapes }.forEach { (typeId, pin) ->
                violations += Violation.Retired(typeId)
                val kind = if (pin.dataClass == SchemaDataClassification.DataClass.DATA) {
                    ChangeKind.DATA_RESHAPED
                } else {
                    ChangeKind.API_RESHAPED
                }
                observe(pin.serviceId, Change(kind, typeId, "retired"))
            }
            pinnedRelations.filterKeys { it !in liveRelations }.forEach { (propertyId, owner) ->
                violations += Violation.RelationChanged(propertyId, owner.takeUnless { it == NO_SERVICE }, isNew = false)
                observe(owner, Change(ChangeKind.API_RESHAPED, propertyId, "relation retired"))
            }
        }

        // Every service the live registry declares, and `:core`, against its pinned numbers.
        val liveNumbers = live.serviceSchemas().associate { it.id.get() to live.numbersOf(it.id.get()) } +
            (NO_SERVICE to live.numbersOf(null))
        for ((key, numbers) in liveNumbers) {
            val serviceId = key.takeUnless { it == NO_SERVICE }
            val pin = pinnedNumbers[key]
            val observed = changes[key].orEmpty()
            if (pin == null) {
                // A service the baseline has never seen owes nothing to anyone yet. One whose
                // pinned types moved has lost its `@service` line, and the rules with it.
                val moved = observed.filter { it.kind == ChangeKind.DATA_RESHAPED || it.kind == ChangeKind.API_RESHAPED }
                violations += if (moved.isEmpty()) {
                    Violation.StaleNumbers(serviceId, null, numbers)
                } else {
                    Violation.NumbersOwed(
                        serviceId, numbers, numbers,
                        listOf("restore this service's `@service` line: its pinned types changed and there is nothing to judge them by."),
                        moved,
                    )
                }
                continue
            }
            val owed = owedBy(
                kinds = observed.map { it.kind }.toSet(),
                pinned = pin,
                live = numbers,
                dataBumpAcknowledged = dataBumpKey(serviceId, numbers.version) in acknowledgedDataBumps,
            )
            when {
                owed.isNotEmpty() -> violations += Violation.NumbersOwed(serviceId, pin, numbers, owed, observed)
                pin != numbers -> violations += Violation.StaleNumbers(serviceId, pin, numbers)
            }
        }

        val liveOpen = LinkedHashMap<String, SchemaDataClassification.Problem.OpenField>()
        for (problem in classification.problems) {
            when (problem) {
                is SchemaDataClassification.Problem.OpenField -> liveOpen[problem.openFieldKey()] = problem
                is SchemaDataClassification.Problem.UnboundedSlot ->
                    violations += Violation.SlotUnsound(problem.hostTypeId, problem.describe())
                is SchemaDataClassification.Problem.UnresolvedHold ->
                    // A narrower registry legitimately lacks the service that owns a held type.
                    if (expectExhaustive) violations += Violation.SlotUnsound(problem.hostTypeId, problem.describe())
                is SchemaDataClassification.Problem.NestedSlotHost ->
                    violations += Violation.SlotUnsound(problem.hostTypeId, problem.describe())
            }
        }
        liveOpen.filterKeys { it !in pinnedOpenFields }.values.forEach {
            violations += Violation.OpenFieldChanged(it.hostTypeId, it.fieldId, it.openTypeId, isNew = true)
        }

        if (expectExhaustive) {
            pinnedOpenFields.filterNot { it in liveOpen }.forEach { key ->
                val (host, field, open) = key.split(SEP, limit = 3)
                violations += Violation.OpenFieldChanged(host, field, open, isNew = false)
            }
        }
        return violations
    }

    companion object {

        /** Field separator in the pinned format. Absent from every type/field id. */
        private const val SEP = '|'

        /** Stands in for an unattributable type's service id (see [PinnedShape]). */
        const val NO_SERVICE = "-"

        /**
         * Parses the pinned format — `typeId|serviceId|version|class|shape` per line;
         * blank lines and `#` comments skipped, so the pinned file can carry a
         * header explaining how to regenerate it.
         */
        fun parse(text: String): SchemaShapeBaseline {
            val lines = text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
            val openFields = lines
                .filter { it.startsWith(OPEN_PREFIX) }
                .map { line ->
                    line.removePrefix(OPEN_PREFIX).also {
                        require(it.split(SEP).size == 3) { "Malformed baseline line: '$line'" }
                    }
                }
                .toSet()
            val numbers = lines
                .filter { it.startsWith(SERVICE_PREFIX) }
                .associate { line ->
                    val parts = line.removePrefix(SERVICE_PREFIX).split(SEP)
                    val ints = parts.drop(1).map { it.toIntOrNull() }
                    require(parts.size == 4 && ints.none { it == null }) { "Malformed baseline line: '$line'" }
                    parts[0] to ServiceNumbers(ints[0]!!, ints[1]!!, ints[2]!!)
                }
            val relations = lines
                .filter { it.startsWith(RELATION_PREFIX) }
                .associate { line ->
                    val parts = line.removePrefix(RELATION_PREFIX).split(SEP)
                    require(parts.size == 2) { "Malformed baseline line: '$line'" }
                    parts[1] to parts[0]
                }
            val pinned = lines
                .filterNot { it.startsWith(RECORD_MARK) }
                .map { line ->
                    val parts = line.split(SEP, limit = 5)
                    require(parts.size == 5) { "Malformed baseline line: '$line'" }
                    val serviceId = parts[1].takeUnless { it == NO_SERVICE }
                    val version = requireNotNull(parts[2].toIntOrNull()) {
                        "Malformed baseline version in line: '$line'"
                    }
                    val dataClass = requireNotNull(SchemaDataClassification.DataClass.ofToken(parts[3])) {
                        "Malformed baseline class in line: '$line'"
                    }
                    parts[0] to PinnedShape(serviceId, version, parts[4], dataClass)
                }
                .toMap()
            return SchemaShapeBaseline(pinned, openFields, numbers, relations)
        }

        /**
         * What [kinds] of change owe, given the service's [pinned] and [live] numbers: one line
         * per number that is wrong, empty when the declaration answers for everything observed.
         * The table of `core-schema-fence-relaxation.md` §3.2.
         */
        internal fun owedBy(
            kinds: Set<ChangeKind>,
            pinned: ServiceNumbers,
            live: ServiceNumbers,
            dataBumpAcknowledged: Boolean = false,
        ): List<String> {
            val dataChanged = ChangeKind.DATA_RESHAPED in kinds || ChangeKind.DATA_ADDED in kinds
            val reshaped = ChangeKind.DATA_RESHAPED in kinds || ChangeKind.API_RESHAPED in kinds
            return buildList {
                // A number that went down re-admits what a bump cut off: apps a raised floor
                // refused, devices a data version fenced.
                listOf(
                    Triple("version", pinned.version, live.version),
                    Triple("apiVersion", pinned.apiVersion, live.apiVersion),
                    Triple("apiFloor", pinned.apiFloor, live.apiFloor),
                ).filter { (_, was, now) -> now < was }.forEach { (name, was, now) ->
                    add(
                        "`$name` went down ($was → $now). These numbers only rise. If the pinned " +
                            "value was itself a mistake, correct its `@service` line by hand, in " +
                            "a diff that says so."
                    )
                }
                if (dataChanged && live.version <= pinned.version) {
                    add(
                        "bump `version` (${pinned.version} → ${pinned.version + 1}) and register its " +
                            "SchemaMigration step: something stored or synced changed, and older " +
                            "devices must be fenced. An empty step is correct for an addition."
                    )
                }
                if (kinds.isNotEmpty() && live.apiVersion <= pinned.apiVersion) {
                    add(
                        "bump `apiVersion` (${pinned.apiVersion} → ${pinned.apiVersion + 1}): the " +
                            "other binary on this device sees every one of these changes."
                    )
                }
                // Judged against the API version the service is owed, so that one run names
                // everything and a floor that happens to equal a stale API version does not pass.
                if (reshaped && live.apiFloor != maxOf(live.apiVersion, pinned.apiVersion + 1)) {
                    add(
                        "raise `apiFloor` to the new `apiVersion`: a reshape in place or a removal " +
                            "is misread by an app built before it. Adding a new operation or type " +
                            "beside the old one would leave the floor alone."
                    )
                }
                if (!dataChanged && live.version > pinned.version && !dataBumpAcknowledged) {
                    add(
                        "do NOT bump `version` (${pinned.version} → ${live.version}): nothing stored " +
                            "or synced changed, and `version` fences every older device in every " +
                            "realm. Put it back and bump `apiVersion` only. If something stored or " +
                            "synced did change that no pinned line shows, acknowledge the bump " +
                            "where the check is called."
                    )
                }
            }
        }

        /** How [check]'s `acknowledgedDataBumps` names one bump. */
        fun dataBumpKey(serviceId: String?, version: Int): String = "${serviceId ?: NO_SERVICE}@$version"

        /** Every non-type line starts with this; no type id does. */
        private const val RECORD_MARK = "@"

        /** `@service|serviceId|version|apiVersion|apiFloor`, with [NO_SERVICE] for `:core`. */
        private const val SERVICE_PREFIX = "@service|"

        /** `@relation|serviceId|propertyId`: a relation and the service that owns it. */
        private const val RELATION_PREFIX = "@relation|"

        /**
         * Starts a line that pins one open field: `@open|hostTypeId|fieldId|openTypeId`. `@` begins
         * no type id, so the line cannot be taken for a type's.
         */
        private const val OPEN_PREFIX = "@open|"

        private fun SchemaDataClassification.Problem.OpenField.openFieldKey(): String =
            listOf(hostTypeId, fieldId, openTypeId).joinToString(SEP.toString())

        /**
         * Pins [live]'s current state — the generator half of [parse].
         *
         * ⚠ `sortedBy`, not `toSortedMap`: the latter is a JVM-only stdlib
         * extension and this file is `commonMain`, so using it broke
         * `:core-common:compileKotlinJs` (and with it the web build) while every
         * JVM/desktop task stayed green.
         */
        fun render(live: SchemaRegistry): String {
            val classification = SchemaDataClassification.of(live)
            val openLines = classification.problems
                .filterIsInstance<SchemaDataClassification.Problem.OpenField>()
                .map { OPEN_PREFIX + it.openFieldKey() }
                .distinct()
                .sorted()
            val typeLines = live.pinnedShapes()
                .entries
                .sortedBy { it.key }
                .joinToString("\n") { (typeId, shape) ->
                    val serviceId = live.owningServiceOf(typeId)
                    val version = live.numbersOf(serviceId).version
                    listOf(
                        typeId,
                        serviceId ?: NO_SERVICE,
                        version.toString(),
                        classification.classOf(typeId).token,
                        shape,
                    ).joinToString(SEP.toString())
                }
            // A service's schema is registered by each of its modules: one line per id.
            val serviceLines = (live.serviceSchemas().map { it.id.get() } + NO_SERVICE)
                .distinct()
                .sorted()
                .map { key ->
                    val n = live.numbersOf(key.takeUnless { it == NO_SERVICE })
                    SERVICE_PREFIX + listOf(key, n.version, n.apiVersion, n.apiFloor).joinToString(SEP.toString())
                }
            val relationLines = live.ownedRelations()
                .map { (propertyId, owner) -> RELATION_PREFIX + owner + SEP + propertyId }
                .sorted()
            return (listOf(typeLines) + serviceLines + relationLines + openLines).joinToString("\n")
        }

        /**
         * Everything this baseline pins: composites by positional layout, **and constants by
         * existence**.
         *
         * ⚠⚠ Constants are pinned too. A `TConstant` is an identity, not a layout, so it has no
         * positional shape to protect — but adding a member to a sealed family (a new
         * `FileCategory`, a new `PairingFailure`) changes the **wire vocabulary**, and with only
         * layouts pinned every guard stays green and no version bump is required.
         *
         * That matters because House Rule 9 offers this baseline as the reason an author does not
         * have to be sure: *"Unsure whether you reshaped anything? You do not have to be."* For a
         * constant-only change that reassurance would be false. The announce compares a per-service
         * version vector, so it catches the skew — **if** the version moved, and nothing else makes it.
         *
         * The failure is not loud: a peer sends an id this build cannot resolve,
         * `BinaryParser` throws `UnknownTypeTagException`, and because that is an
         * `IllegalStateException` raised *outside* the executor's own `try`, it surfaces to an app
         * as a failed read — which every repository reports as **"Control is unreachable"**. The
         * proxy is fine; the client is out of date, which is exactly what the schema-skew surface
         * (SK-1…SK-4) exists to say and never gets the chance to.
         */
        private fun SchemaRegistry.pinnedShapes(): Map<String, String> =
            compositeShapes() + constantShapes()

        /**
         * Every registered constant, keyed by id, valued by the family it belongs to.
         *
         * ⚠ The value is the **parent** id rather than a layout, because a constant has none — and
         * it is not merely filler: it makes the diff read as *"a new member of `FileCategory`"*
         * rather than a bare id, and it means a constant that changes families is a shape change
         * rather than a silent retire-plus-add.
         *
         * ⚠ Added and removed constants both surface through the checks that already exist —
         * [Violation.Unpinned] and [Violation.Retired] — so `check` treats them like any type.
         */
        private fun SchemaRegistry.constantShapes(): Map<String, String> =
            allSchemas()
                .filterIsInstance<ConstantSchema>()
                .associate { it.id.get() to "$CONSTANT_PREFIX${it.parent?.id?.get() ?: "?"}" }

        /**
         * Marks a pinned line as a constant rather than a positional layout.
         *
         * ⚠ Read back out of the pinned *shape* rather than carried in a column of its own, so a
         * constant's line has the same columns as a composite's.
         */
        private const val CONSTANT_PREFIX = "constant@"

        internal fun String.isConstantShape(): Boolean = startsWith(CONSTANT_PREFIX)

        /**
         * Every registered composite that **has** a positional layout, keyed by
         * type id.
         *
         * ⚠ The `isNotEmpty()` filter is load-bearing, not tidying. A registry
         * holds far more than data types: `ModuleConfigurationImpl.registerFields`
         * synthesises a placeholder schema for **every field id it ever sees**, and
         * relation/service/trait schemas are composites too. All of them have empty
         * `values`, so pinning them would add thousands of content-free lines and
         * bury the diff that is this baseline's entire product.
         *
         * Sound because a composite with no fields has no positional decode plan
         * to protect — there is nothing an older reader could mis-parse. A type
         * that *gains* its first field appears as a new entry
         * ([Violation.Unpinned]) rather than slipping through.
         */
        private fun SchemaRegistry.compositeShapes(): Map<String, String> =
            allSchemas()
                .filterIsInstance<CompositeSchema>()
                .associate { it.id.get() to it.shapeFingerprint() }
                .filterValues { it.isNotEmpty() }

        /**
         * The numbers [serviceId] declares, or `:core`'s three constants for an unattributable
         * type: the same values the data and API vectors put in their core slot.
         */
        private fun SchemaRegistry.numbersOf(serviceId: String?): ServiceNumbers =
            serviceId
                ?.let { id -> serviceSchemas().firstOrNull { it.id.get() == id } }
                ?.let { ServiceNumbers(it.version, it.apiVersion, it.apiFloor) }
                ?: ServiceNumbers(TENSHU_STORAGE_FORMAT_VERSION, TENSHU_CORE_API_VERSION, TENSHU_CORE_API_FLOOR)

        /**
         * Every registered relation's property id, mapped to the service that owns it: the
         * property's own module, else its receiver's, else [NO_SERVICE]. A relation is something
         * a client can ask for, so one more is an API addition and one fewer breaks whoever asks.
         */
        private fun SchemaRegistry.ownedRelations(): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((receiverTypeId, propertyId) in registeredRelations()) {
                if (propertyId in out) continue
                out[propertyId] = owningServiceOf(propertyId) ?: owningServiceOf(receiverTypeId) ?: NO_SERVICE
            }
            return out
        }

        /**
         * Whether [typeId] went from [pinnedShape] to [liveShape] only by gaining optional
         * parameters at the end of a **terminal operation**, the one reshape an older caller
         * survives: its request buffer ends with that operation, and the parser reads an optional
         * field past the end of the buffer as null. Anything else moves bytes an older build reads.
         *
         * ⚠ Rests on a terminal operation being the last element of its callstack. Nothing
         * enforces that; every caller in the tree today sends it last.
         */
        private fun SchemaRegistry.isToleratedAppend(typeId: String, pinnedShape: String, liveShape: String): Boolean {
            val schema = getSchema(typeId) as? OperationSchema ?: return false
            if (!schema.hasTrait(TerminalOperation.ID)) return false
            if (pinnedShape.returnEntry() != liveShape.returnEntry()) return false
            val before = pinnedShape.withoutReturnEntry().split(",").filter { it.isNotEmpty() }
            val after = liveShape.withoutReturnEntry().split(",").filter { it.isNotEmpty() }
            // ⚠ Optionality from the schema, not the rendered entry: a required field with no
            // base type renders `field@?` and would read as optional.
            val appended = schema.structuralShape()
                .filterNot { (fieldId, _, _) -> fieldId == RETURN_SHAPE_KEY }
                .drop(before.size)
            return after.size > before.size &&
                after.take(before.size) == before &&
                appended.all { (_, _, isOptional) -> isOptional }
        }
    }
}

/**
 * This composite's positional shape as one stable line: `fieldId@typeId` per
 * field in declaration order, `?`-suffixed when optional.
 *
 * Deliberately the same information [structurallyEquals] compares — ordered
 * `(field id, base type id, isOptional)`. Rendered readably rather than hashed
 * so a baseline diff shows *what* moved (which field, to which position), which
 * is the whole review signal for a positional format.
 */
fun CompositeSchema.shapeFingerprint(): String =
    structuralShape().joinToString(",") { (fieldId, typeId, isOptional) ->
        "$fieldId@${typeId ?: "?"}${if (isOptional) "?" else ""}"
    }

private fun String.returnEntry(): String? =
    split(",").firstOrNull { it.startsWith(RETURN_SHAPE_KEY) }

private fun String.withoutReturnEntry(): String =
    split(",").filterNot { it.startsWith(RETURN_SHAPE_KEY) }.joinToString(",")

/**
 * Renders [violations] as the actionable failure message a developer sees, or
 * `null` when there is nothing to report.
 */
fun formatShapeBaselineFailure(
    violations: List<SchemaShapeBaseline.Violation>,
    regenerateHint: String,
): String? {
    if (violations.isEmpty()) return null

    val owed = violations.filterIsInstance<SchemaShapeBaseline.Violation.NumbersOwed>()
    val staleNumbers = violations.filterIsInstance<SchemaShapeBaseline.Violation.StaleNumbers>()
    val relations = violations.filterIsInstance<SchemaShapeBaseline.Violation.RelationChanged>()
    val stale = violations.filterIsInstance<SchemaShapeBaseline.Violation.StaleBaseline>()
    val unpinned = violations.filterIsInstance<SchemaShapeBaseline.Violation.Unpinned>()
    val retired = violations.filterIsInstance<SchemaShapeBaseline.Violation.Retired>()
    val reclassified = violations.filterIsInstance<SchemaShapeBaseline.Violation.ClassChanged>()
    val unsound = violations.filterIsInstance<SchemaShapeBaseline.Violation.SlotUnsound>()
    val openChanged = violations.filterIsInstance<SchemaShapeBaseline.Violation.OpenFieldChanged>()

    return buildString {
        if (unsound.isNotEmpty()) {
            appendLine(
                "${unsound.size} genericData slot(s) make the data/API classification unsound. " +
                    "A slot in a stored row reaches exactly the types its `of` names, and the " +
                    "write check looks at the saved row's own slots. Fix the declaration; " +
                    "regenerating does not answer this:"
            )
            unsound.forEach { appendLine("  - ${it.description}") }
        }
        if (openChanged.isNotEmpty()) {
            appendLine(
                "${openChanged.size} open field(s) differ from the pinned list. A field of a " +
                    "stored or synced type that is typed as a universal base can hold any " +
                    "registered type, and the schema cannot say which. Prefer a concrete type or " +
                    "a bounded genericData slot; if the field must stay open, regenerate the " +
                    "baseline so the addition is reviewed:"
            )
            openChanged.forEach {
                val what = if (it.isNew) "new" else "gone"
                appendLine("  - $what: ${it.fieldId} of ${it.typeId} (typed ${it.openTypeId})")
            }
        }
        if (owed.isNotEmpty()) {
            appendLine(
                "${owed.size} service(s) changed and their declared numbers do not answer for it " +
                    "(House Rule 9, core-schema-fence-relaxation.md §3.2). `version` is the data " +
                    "version and fences other devices; `apiVersion` and `apiFloor` gate only the " +
                    "app↔Control session. Fix the declaration; regenerating does not answer this:"
            )
            owed.forEach { v ->
                appendLine(
                    "  ${v.serviceId ?: "core"} (pinned version ${v.pinned.version} / apiVersion " +
                        "${v.pinned.apiVersion} / apiFloor ${v.pinned.apiFloor}, declared " +
                        "${v.live.version} / ${v.live.apiVersion} / ${v.live.apiFloor}):"
                )
                v.owed.forEach { appendLine("    → $it") }
                v.changes.forEach { change ->
                    appendLine("    - ${change.kind.label}: ${change.what}")
                    change.detail?.let { appendLine("      $it") }
                }
            }
        }
        if (stale.isNotEmpty()) {
            appendLine(
                // ⚠ Two different causes reach this branch, and naming only the first sends an
                // author diffing for a positional change that does not exist: a shape change that
                // WAS accounted for by a bump, and a bump that reshaped nothing at all (which must
                // still move the pin, or the guard disarms itself for that service).
                "${stale.size} type(s) have a stale pinned line: the shape changed, or the " +
                    "service's version moved. Not a defect in itself. Regenerate the baseline:"
            )
            stale.forEach {
                appendLine("  - ${it.typeId} (v${it.pinnedVersion} → v${it.liveVersion})")
            }
        }
        val newConstants = unpinned.filter { it.isConstant }
        if (newConstants.isNotEmpty()) {
            appendLine(
                "${newConstants.size} new CONSTANT(s) widen the vocabulary of a family older " +
                    "builds already read: sent one, they cannot resolve the id and throw " +
                    "mid-parse. Regenerate the baseline once the numbers above are right:"
            )
            newConstants.forEach {
                appendLine("  - ${it.typeId} (service ${it.serviceId ?: "core"})")
            }
        }
        val newComposites = unpinned.filterNot { it.isConstant }
        if (newComposites.isNotEmpty()) {
            appendLine(
                "${newComposites.size} new type(s) are not pinned yet. Regenerate the baseline:"
            )
            newComposites.forEach { appendLine("  - ${it.typeId} (service ${it.serviceId ?: "core"})") }
        }
        if (reclassified.isNotEmpty()) {
            appendLine(
                "${reclassified.size} type(s) moved between `data` (stored or synced) and `api` " +
                    "(seen only by the other binary on this device). A type that became data can " +
                    "now reach other devices. Check that this is intended, then regenerate the " +
                    "baseline:"
            )
            reclassified.forEach {
                val why = it.reachedVia?.let { via -> ", reached as $via" }.orEmpty()
                appendLine("  - ${it.typeId} (${it.pinnedClass.token} → ${it.liveClass.token}$why)")
            }
        }
        if (relations.isNotEmpty()) {
            appendLine("${relations.size} relation(s) differ from the pinned list. Regenerate the baseline:")
            relations.forEach {
                appendLine("  - ${if (it.isNew) "new" else "gone"}: ${it.typeId} (service ${it.serviceId ?: "core"})")
            }
        }
        if (staleNumbers.isNotEmpty()) {
            appendLine("${staleNumbers.size} service(s) have no pinned numbers or stale ones. Regenerate the baseline:")
            staleNumbers.forEach {
                appendLine("  - ${it.serviceId ?: "core"} (declared ${it.live.version} / ${it.live.apiVersion} / ${it.live.apiFloor})")
            }
        }
        if (retired.isNotEmpty()) {
            appendLine(
                "${retired.size} pinned type(s) no longer exist. If that is intentional, " +
                    "regenerate the baseline:"
            )
            retired.forEach { appendLine("  - ${it.typeId}") }
        }
        append(regenerateHint)
    }
}
