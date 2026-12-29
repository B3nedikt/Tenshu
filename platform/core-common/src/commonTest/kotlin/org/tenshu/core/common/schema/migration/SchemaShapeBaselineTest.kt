package org.tenshu.core.common.schema.migration

import org.tenshu.core.schema.GenericData
import org.tenshu.core.schema.Field
import org.tenshu.core.Data
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.Syncable
import org.tenshu.core.TByteArray
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.impl.TByteArrayDto
import org.tenshu.core.common.module.valueProperty
import org.tenshu.core.relation.valueProperty
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.constant
import org.tenshu.core.common.module.service
import org.tenshu.core.collection.list.TList
import org.tenshu.core.schema.unionType
import org.tenshu.core.schema.serviceDataRelation as serviceDataRelationSchema
import org.tenshu.core.schema.typeOf
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.operation
import org.tenshu.core.common.module.operation
import org.tenshu.core.Operation
import org.tenshu.core.trait.TerminalOperation
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.constant as constantSchema
import org.tenshu.core.schema.field
import org.tenshu.core.schema.int
import org.tenshu.core.schema.typeVar
import org.tenshu.core.schema.service as serviceSchema
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The E2j-1 shape baseline (`core-schema-evolution.md` §8.9): a positional
 * reshape without a service-version bump must fail loudly, because after E2j-2
 * retires the format-version wipe that same mistake is silent corruption rather
 * than a spurious resync.
 */
class SchemaShapeBaselineTest {

    private val pinnedId = "tenshu/test/baseline/pinned"
    private val fieldA = "$pinnedId/a"
    private val fieldB = "$pinnedId/b"

    private val shapeV1: CompositeSchema = composite(pinnedId, fields = { string(fieldA) })

    /** One field appended — the "additive is still breaking" case (§2 fact 1). */
    private val shapeV2: CompositeSchema = composite(
        pinnedId,
        fields = { string(fieldA); string(fieldB, isOptional = true) }
    )

    private fun registry(
        schema: CompositeSchema?,
        serviceVersion: Int = 1,
        withService: Boolean = true,
        apiVersion: Int = serviceVersion,
        apiFloor: Int = 1,
    ): SchemaRegistry = createCoreTestRegistry().apply {
        registerConfig(tModule {
            if (withService) {
                service(serviceSchema(THING_SERVICE_ID, version = serviceVersion, apiVersion = apiVersion, apiFloor = apiFloor))
            }
            schema?.let { composite(it) }
        })
    }

    private fun List<SchemaShapeBaseline.Violation>.owed() =
        filterIsInstance<SchemaShapeBaseline.Violation.NumbersOwed>()

    private fun baselineOf(live: SchemaRegistry) =
        SchemaShapeBaseline.parse(SchemaShapeBaseline.render(live))

    // ── constants (the wire-vocabulary half) ─────────────────────────────────────────────────

    private val familyId = "tenshu/test/baseline/family"
    private val family = constantSchema(familyId)
    private val memberOne = constantSchema("$familyId/one", family)
    private val memberTwo = constantSchema("$familyId/two", family)

    /** A registry holding the family plus whichever members are passed. */
    private fun constantRegistry(
        members: List<org.tenshu.core.schema.ConstantSchema>,
        serviceVersion: Int = 1,
    ): SchemaRegistry = createCoreTestRegistry().apply {
        registerConfig(tModule {
            service(serviceSchema(id = THING_SERVICE_ID, version = serviceVersion))
            constant(family)
            members.forEach { constant(it) }
        })
    }

    @Test
    fun aConstantIsPinnedAtAllAndCarriesItsFamily() {
        // ⚠⚠ The hole this closes. Constants have no positional layout, so they were invisible to
        // a baseline that walked composites only — and adding one changed the wire vocabulary with
        // every guard green and no version bump required.
        val rendered = SchemaShapeBaseline.render(constantRegistry(listOf(memberOne)))

        assertTrue(
            rendered.lines().any { it.startsWith("$familyId/one|") && it.endsWith("constant@$familyId") },
            "a constant must be pinned, and name the family it belongs to. Got:\n$rendered",
        )
    }

    @Test
    fun aNewConstantIsAViolationAndIsFlaggedAsAConstant() {
        // ⚠⚠ Flagged, because the instruction differs from a new composite's. A new composite is
        // safe — nothing older can be handed one. A new constant joins a family older peers already
        // read, so they are sent an id they cannot resolve and throw mid-parse.
        val pinned = baselineOf(constantRegistry(listOf(memberOne)))

        val violations = pinned.check(constantRegistry(listOf(memberOne, memberTwo)))

        val unpinned = violations.filterIsInstance<SchemaShapeBaseline.Violation.Unpinned>()
        assertEquals(listOf("$familyId/two"), unpinned.map { it.typeId })
        assertTrue(unpinned.single().isConstant, "a new constant must be flagged as one")
    }

    @Test
    fun aRemovedConstantIsReportedAsRetired() {
        // ⚠ The other direction, and it is not symmetric-but-harmless: retiring a constant that an
        // older peer still *sends* leaves this build unable to parse it.
        val pinned = baselineOf(constantRegistry(listOf(memberOne, memberTwo)))

        val violations = pinned.check(constantRegistry(listOf(memberOne)), expectExhaustive = true)

        assertEquals(
            listOf("$familyId/two"),
            violations.filterIsInstance<SchemaShapeBaseline.Violation.Retired>().map { it.typeId },
        )
    }

    @Test
    fun anUnchangedConstantSetReportsNothing() {
        // ⚠ The control: `check` and `render` must read the SAME source. When only `render` knew
        // about constants, every pinned constant came back as Retired on the very first run.
        val live = constantRegistry(listOf(memberOne, memberTwo))

        assertEquals(emptyList(), baselineOf(live).check(live, expectExhaustive = true))
    }

    @Test
    fun renderRoundTripsThroughParseAndFindsNothingToReport() {
        val live = registry(shapeV1)
        assertEquals(emptyList(), baselineOf(live).check(live, expectExhaustive = true))
    }

    @Test
    fun anApiReshapeWithNoBumpOwesTheApiVersionAndTheFloorAndNamesBothShapes() {
        val baseline = baselineOf(registry(shapeV1))

        val violations = baseline.check(registry(shapeV2))

        val owed = violations.owed().single()
        assertEquals(THING_SERVICE_ID, owed.serviceId)
        assertEquals(2, owed.owed.size, owed.owed.toString())
        assertTrue(owed.owed.any { "bump `apiVersion`" in it } && owed.owed.any { "raise `apiFloor`" in it })
        assertEquals(SchemaShapeBaseline.ChangeKind.API_RESHAPED, owed.changes.single().kind)

        val message = formatShapeBaselineFailure(violations, regenerateHint = "regen hint")!!
        assertTrue("regenerating does not answer this" in message, message)
        assertTrue(pinnedId in message && fieldB in message && "regen hint" in message, message)
    }

    @Test
    fun anApiReshapeIsAnsweredByTheApiVersionAndTheFloorAlone() {
        val baseline = baselineOf(registry(shapeV1))

        val violations = baseline.check(registry(shapeV2, serviceVersion = 1, apiVersion = 2, apiFloor = 2))

        assertEquals(emptyList(), violations.owed(), violations.toString())
        // Still not green: the pinned lines have to be regenerated.
        assertTrue(violations.any { it is SchemaShapeBaseline.Violation.StaleBaseline }, violations.toString())
        assertTrue(violations.any { it is SchemaShapeBaseline.Violation.StaleNumbers }, violations.toString())
    }

    @Test
    fun anApiReshapeThatLeavesTheFloorBehindStillOwesTheFloor() {
        val baseline = baselineOf(registry(shapeV1))

        val owed = baseline.check(registry(shapeV2, apiVersion = 2, apiFloor = 1)).owed().single()

        assertTrue(owed.owed.single().startsWith("raise `apiFloor`"), owed.owed.toString())
    }

    /** ⭐ The rule the split exists for: bytes that never leave the device must not fence a realm. */
    @Test
    fun anApiReshapeMustNotMoveTheDataVersion() {
        val baseline = baselineOf(registry(shapeV1))

        val owed = baseline.check(registry(shapeV2, serviceVersion = 2, apiVersion = 2, apiFloor = 2)).owed().single()

        assertTrue(owed.owed.single().startsWith("do NOT bump `version`"), owed.owed.toString())
    }

    @Test
    fun aDataBumpOverNothingAtAllIsRefusedUnlessItIsAcknowledged() {
        val baseline = baselineOf(registry(shapeV1))
        val bumped = registry(shapeV1, serviceVersion = 2)

        assertTrue(baseline.check(bumped).owed().single().owed.single().startsWith("do NOT bump `version`"))
        assertEquals(
            emptyList(),
            baseline.check(
                bumped,
                acknowledgedDataBumps = setOf(SchemaShapeBaseline.dataBumpKey(THING_SERVICE_ID, 2)),
            ).owed(),
        )
        // The acknowledgement names one version: the next bump is judged afresh.
        assertEquals(
            1,
            baseline.check(
                registry(shapeV1, serviceVersion = 3),
                acknowledgedDataBumps = setOf(SchemaShapeBaseline.dataBumpKey(THING_SERVICE_ID, 2)),
            ).owed().size,
        )
    }

    @Test
    fun anApiOnlyBumpOverNothingIsOnlyAStaleLine() {
        val baseline = baselineOf(registry(shapeV1))

        val violations = baseline.check(registry(shapeV1, apiVersion = 2))

        assertEquals(
            listOf<SchemaShapeBaseline.Violation>(
                SchemaShapeBaseline.Violation.StaleNumbers(
                    THING_SERVICE_ID,
                    SchemaShapeBaseline.ServiceNumbers(1, 1, 1),
                    SchemaShapeBaseline.ServiceNumbers(1, 2, 1),
                ),
            ),
            violations,
        )
    }

    @Test
    fun aDataReshapeOwesAllThreeNumbers() {
        val baseline = baselineOf(registryWith(shapeV1, storedRow))
        fun live(version: Int, apiVersion: Int, apiFloor: Int) = createCoreTestRegistry().apply {
            registerConfig(tModule {
                service(serviceSchema(THING_SERVICE_ID, version = version, apiVersion = apiVersion, apiFloor = apiFloor))
                composite(shapeV2)
                composite(storedRow)
            })
        }

        val none = baseline.check(live(1, 1, 1)).owed().single()
        assertEquals(3, none.owed.size, none.owed.toString())
        assertEquals(SchemaShapeBaseline.ChangeKind.DATA_RESHAPED, none.changes.single().kind)
        // The API version alone does not answer for a stored shape.
        assertTrue(baseline.check(live(1, 2, 2)).owed().single().owed.single().startsWith("bump `version`"))
        assertTrue(baseline.check(live(2, 2, 1)).owed().single().owed.single().startsWith("raise `apiFloor`"))
        assertEquals(emptyList(), baseline.check(live(2, 2, 2)).owed())
    }

    @Test
    fun aNewSyncedTypeOwesTheDataAndApiVersionsAndLeavesTheFloorAlone() {
        val baseline = baselineOf(registryWith(shapeV1))
        fun live(version: Int, apiVersion: Int) = createCoreTestRegistry().apply {
            registerConfig(tModule {
                service(serviceSchema(THING_SERVICE_ID, version = version, apiVersion = apiVersion))
                composite(shapeV1)
                composite(storedRow)
            })
        }

        val none = baseline.check(live(1, 1)).owed().single()
        assertEquals(2, none.owed.size, none.owed.toString())
        // `shapeV1` became data through the new row, and the row itself is new.
        assertTrue(none.changes.all { it.kind == SchemaShapeBaseline.ChangeKind.DATA_ADDED }, none.changes.toString())
        assertEquals(emptyList(), baseline.check(live(2, 2)).owed())
    }

    /**
     * A row this device stores and never sends: a queue entry, a ledger row. No peer can be
     * handed one and no stored row changes shape, so fencing every older device for it is wrong.
     */
    @Test
    fun aNewDeviceLocalTypeOwesTheApiVersionAndMustNotMoveTheDataVersion() {
        val localId = "tenshu/test/baseline/local"
        val localRow = composite(
            id = localId,
            traits = listOf(stringDataId("$localId/dataIdProvider", "$localId/key")),
            fields = {
                string("$localId/key")
                composite("$localId/embedded", type = shapeV1)
            },
        )
        val baseline = baselineOf(registryWith(shapeV1))
        fun live(version: Int, apiVersion: Int, declared: Boolean = true, alsoSynced: Boolean = false) =
            createCoreTestRegistry().apply {
                registerConfig(tModule {
                    service(serviceSchema(THING_SERVICE_ID, version = version, apiVersion = apiVersion))
                    composite(shapeV1)
                    composite(localRow)
                    if (declared) registerDeviceLocal(localId)
                    if (alsoSynced) composite(storedRow)
                })
            }

        val none = baseline.check(live(1, 1)).owed().single()
        assertTrue(none.changes.all { it.kind == SchemaShapeBaseline.ChangeKind.LOCAL_ADDED }, none.changes.toString())
        assertTrue(none.owed.single().startsWith("bump `apiVersion`"), none.owed.toString())
        assertEquals(emptyList(), baseline.check(live(1, 2)).owed())
        assertTrue(baseline.check(live(2, 2)).owed().single().owed.single().startsWith("do NOT bump `version`"))

        // A declaration on a type that syncs is ignored: it is data whatever the module says.
        val syncing = createCoreTestRegistry().apply {
            registerConfig(tModule {
                service(serviceSchema(THING_SERVICE_ID, version = 1, apiVersion = 2))
                composite(shapeV1)
                composite(storedRow)
                registerDeviceLocal(storedRow.id.get())
            })
        }
        assertTrue(baseline.check(syncing).owed().single().owed.single().startsWith("bump `version`"))
        // Undeclared, a stored row with an identity is taken for data: the safe reading.
        assertTrue(baseline.check(live(1, 2, declared = false)).owed().single().owed.single().startsWith("bump `version`"))
        // And a type a synced row embeds is data, though a device-local row embeds it too.
        val shared = baseline.check(live(1, 2, alsoSynced = true)).owed().single()
        assertTrue(shared.owed.single().startsWith("bump `version`"), shared.owed.toString())
        assertTrue(
            shared.changes.any { it.what == pinnedId && it.kind == SchemaShapeBaseline.ChangeKind.DATA_ADDED },
            shared.changes.toString(),
        )
    }

    /**
     * A device-local row an app reads is exposed through a service relation. The relation is
     * a read surface, so it must not make the row data; one that also reads a synced type
     * is a root like any other.
     */
    @Test
    fun aRelationOverOnlyDeviceLocalRowsLeavesThemDeviceLocal() {
        val localId = "tenshu/test/baseline/localRead"
        val localRow = composite(
            id = localId,
            traits = listOf(stringDataId("$localId/dataIdProvider", "$localId/key")),
            fields = { string("$localId/key") },
        )
        val baseline = baselineOf(registryWith(shapeV1))
        fun live(version: Int, mixed: Boolean = false) = createCoreTestRegistry().apply {
            val reads = if (mixed) TList.typeOf(unionType(localRow, shapeV1)) else TList.typeOf(localRow)
            registerConfig(tModule {
                service(
                    serviceSchema(
                        THING_SERVICE_ID,
                        relations = listOf(serviceDataRelationSchema(id = "$localId/relation", type = reads)),
                        version = version,
                        apiVersion = 2,
                    ),
                )
                composite(shapeV1)
                composite(localRow)
                registerDeviceLocal(localId)
            })
        }

        assertEquals(emptyList(), baseline.check(live(1)).owed())
        assertTrue(baseline.check(live(2)).owed().single().owed.single().startsWith("do NOT bump `version`"))
        val mixed = baseline.check(live(1, mixed = true)).owed().single()
        assertTrue(
            mixed.changes.any { it.what == pinnedId && it.kind == SchemaShapeBaseline.ChangeKind.DATA_ADDED },
            mixed.changes.toString(),
        )
    }

    @Test
    fun aClassCorrectionOwesNoBump() {
        val baseline = baselineOf(registryWith(shapeV1))
        val live = createCoreTestRegistry().apply {
            registerConfig(tModule {
                service(serviceSchema(THING_SERVICE_ID, version = 1))
                composite(shapeV1)
                registerPeerPayload(pinnedId)
            })
        }

        assertTrue(baseline.check(live).owed().single().owed.any { it.startsWith("bump `version`") })
        val corrected = baseline.check(live, correctedToData = setOf(pinnedId))
        assertEquals(emptyList(), corrected.owed())
        assertTrue(corrected.any { it is SchemaShapeBaseline.Violation.ClassChanged }, corrected.toString())
    }

    private val relationId = "tenshu/test/baseline/relation"
    private fun relationRegistry(withRelation: Boolean, apiVersion: Int = 1, apiFloor: Int = 1): SchemaRegistry =
        createSyntheticTestRegistry().apply {
            registerConfig(tModule {
                service(serviceSchema(THING_SERVICE_ID, version = 1, apiVersion = apiVersion, apiFloor = apiFloor))
                if (withRelation) {
                    valueProperty(
                        fromId = SyntheticTestData.ID,
                        property = valueProperty<TByteArray>(relationId, TByteArray.Schema),
                    ) { TByteArrayDto(it as ByteArray) }
                }
            })
        }

    /** A relation is something a client can ask for: an older Control answers nothing for it. */
    @Test
    fun aNewRelationOwesTheApiVersionAndARetiredOneTheFloorToo() {
        val without = baselineOf(relationRegistry(withRelation = false))
        val added = without.check(relationRegistry(withRelation = true))
        assertTrue(added.owed().single().owed.single().startsWith("bump `apiVersion`"), added.toString())
        assertEquals(emptyList(), without.check(relationRegistry(withRelation = true, apiVersion = 2)).owed())

        val with = baselineOf(relationRegistry(withRelation = true))
        assertEquals(emptyList(), with.check(relationRegistry(withRelation = false), expectExhaustive = false).owed())
        val gone = with.check(relationRegistry(withRelation = false, apiVersion = 2), expectExhaustive = true)
        assertTrue(gone.owed().single().owed.single().startsWith("raise `apiFloor`"), gone.toString())
    }

    private val opId = "tenshu/test/baseline/op"
    private fun op(vararg extra: Pair<String, Boolean>, terminal: Boolean = true): OperationSchema = operation(
        id = opId,
        params = {
            string("$opId/first")
            extra.forEach { (id, optional) -> string(id, isOptional = optional) }
        },
        traits = if (terminal) listOf(TerminalOperation.Schema) else emptyList(),
    )

    private fun opRegistry(op: OperationSchema, apiVersion: Int = 1): SchemaRegistry =
        createCoreTestRegistry().apply {
            registerConfig(tModule {
                service(serviceSchema(THING_SERVICE_ID, version = 1, apiVersion = apiVersion))
                operation(interfaceClass = Operation::class, protocolSchema = op)
            })
        }

    /** An older caller's shorter bytes parse with the new parameter null, so nobody is cut off. */
    @Test
    fun anOptionalParameterAppendedToATerminalOperationLeavesTheFloorAlone() {
        val baseline = baselineOf(opRegistry(op()))
        val appended = op("$opId/second" to true)

        assertTrue(baseline.check(opRegistry(appended)).owed().single().owed.single().startsWith("bump `apiVersion`"))
        assertEquals(emptyList(), baseline.check(opRegistry(appended, apiVersion = 2)).owed())
    }

    @Test
    fun aRequiredParameterOrANonTerminalOperationStillRaisesTheFloor() {
        val required = baselineOf(opRegistry(op()))
            .check(opRegistry(op("$opId/second" to false), apiVersion = 2))
        assertTrue(required.owed().single().owed.single().startsWith("raise `apiFloor`"), required.toString())

        val chained = baselineOf(opRegistry(op(terminal = false)))
            .check(opRegistry(op("$opId/second" to true, terminal = false), apiVersion = 2))
        assertTrue(chained.owed().single().owed.single().startsWith("raise `apiFloor`"), chained.toString())
    }

    @Test
    fun aRetiredApiTypeOwesTheApiVersionAndTheFloor() {
        val baseline = baselineOf(registry(shapeV1))

        val owed = baseline.check(registry(schema = null), expectExhaustive = true).owed().single()

        assertEquals(2, owed.owed.size, owed.owed.toString())
        assertEquals(emptyList(), baseline.check(registry(schema = null, apiVersion = 2, apiFloor = 2), expectExhaustive = true).owed())
    }

    @Test
    fun aServiceTheBaselineHasNeverSeenOwesNothing() {
        val baseline = baselineOf(registry(shapeV1, withService = false))

        val violations = baseline.check(registry(shapeV1, serviceVersion = 4))

        assertEquals(emptyList(), violations.owed())
        assertTrue(violations.any { it is SchemaShapeBaseline.Violation.StaleNumbers && it.pinned == null })
    }

    @Test
    fun aNumberThatWentDownIsRefused() {
        val baseline = baselineOf(registry(shapeV1, serviceVersion = 2, apiVersion = 5, apiFloor = 4))

        fun owed(version: Int, apiVersion: Int, apiFloor: Int) =
            baseline.check(registry(shapeV1, serviceVersion = version, apiVersion = apiVersion, apiFloor = apiFloor))
                .owed().singleOrNull()?.owed.orEmpty()

        assertTrue(owed(2, 5, 1).single().startsWith("`apiFloor` went down"))
        assertTrue(owed(2, 4, 4).single().startsWith("`apiVersion` went down"))
        assertTrue(owed(1, 5, 4).single().startsWith("`version` went down"))
        assertEquals(emptyList(), owed(2, 5, 4))
    }

    @Test
    fun aReshapeUnderAServiceWhoseNumbersLineIsGoneIsRefused() {
        val rendered = SchemaShapeBaseline.render(registry(shapeV1))
        val withoutTheLine = SchemaShapeBaseline.parse(
            rendered.lineSequence().filterNot { it.startsWith("@service|$THING_SERVICE_ID|") }.joinToString("\n")
        )

        val owed = withoutTheLine.check(registry(shapeV2, apiVersion = 2, apiFloor = 2)).owed().single()

        assertTrue(owed.owed.single().startsWith("restore"), owed.owed.toString())
    }

    /** A required parameter with no base type renders `field@?`, which only looks optional. */
    @Test
    fun aRequiredParameterWithoutABaseTypeIsNotATolerableAppend() {
        fun opWith(extra: Boolean): OperationSchema = operation(
            id = opId,
            params = {
                string("$opId/first")
                if (extra) field("$opId/open", typeVar("T"))
            },
            traits = listOf(TerminalOperation.Schema),
        )
        val violations = baselineOf(opRegistry(opWith(extra = false)))
            .check(opRegistry(opWith(extra = true), apiVersion = 2))

        assertTrue(violations.owed().single().owed.single().startsWith("raise `apiFloor`"), violations.toString())
    }

    @Test
    fun theRuleTable() {
        val pinned = SchemaShapeBaseline.ServiceNumbers(3, 5, 2)
        fun owed(kind: SchemaShapeBaseline.ChangeKind?, version: Int, apiVersion: Int, apiFloor: Int) =
            SchemaShapeBaseline.owedBy(setOfNotNull(kind), pinned, SchemaShapeBaseline.ServiceNumbers(version, apiVersion, apiFloor)).size

        assertEquals(0, owed(SchemaShapeBaseline.ChangeKind.DATA_RESHAPED, 4, 6, 6))
        assertEquals(0, owed(SchemaShapeBaseline.ChangeKind.DATA_ADDED, 4, 6, 2))
        assertEquals(0, owed(SchemaShapeBaseline.ChangeKind.API_RESHAPED, 3, 6, 6))
        assertEquals(0, owed(SchemaShapeBaseline.ChangeKind.API_ADDED, 3, 6, 2))
        assertEquals(0, owed(SchemaShapeBaseline.ChangeKind.API_APPENDED, 3, 6, 2))
        assertEquals(0, owed(null, 3, 6, 4), "an API bump and a raised floor need no change to justify them")
        assertEquals(1, owed(SchemaShapeBaseline.ChangeKind.API_ADDED, 3, 5, 2))
        assertEquals(1, owed(SchemaShapeBaseline.ChangeKind.API_ADDED, 4, 6, 2), "an addition must not move version")
        assertEquals(1, owed(SchemaShapeBaseline.ChangeKind.DATA_ADDED, 3, 6, 2))
    }

    @Test
    fun aNewTypeIsReportedAsUnpinnedRatherThanBlocked() {
        val baseline = baselineOf(registry(schema = null))

        val violations = baseline.check(registry(shapeV1))

        assertEquals(
            listOf(SchemaShapeBaseline.Violation.Unpinned(pinnedId, THING_SERVICE_ID)),
            violations.filterIsInstance<SchemaShapeBaseline.Violation.Unpinned>(),
        )
        // Recorded, and it is something the other binary can now be sent or asked for.
        assertTrue(violations.owed().single().owed.single().startsWith("bump `apiVersion`"))
        assertEquals(emptyList(), baseline.check(registry(shapeV1, apiVersion = 2)).owed())
    }

    @Test
    fun aRetiredTypeIsReportedOnlyWhenTheRegistryIsSupposedToHoldEverything() {
        val baseline = baselineOf(registry(shapeV1))
        val withoutIt = registry(schema = null)

        // A narrower registry legitimately knows fewer types — judging absence would
        // fail every per-app registry that doesn't happen to register this module.
        assertEquals(emptyList(), baseline.check(withoutIt, expectExhaustive = false))
        assertEquals(
            listOf(SchemaShapeBaseline.Violation.Retired(pinnedId)),
            baseline.check(withoutIt, expectExhaustive = true)
                .filterIsInstance<SchemaShapeBaseline.Violation.Retired>(),
        )
    }

    @Test
    fun theSyntheticPerFieldSchemasAreNotPinned() {
        // `ModuleConfigurationImpl.registerFields` registers a placeholder schema for
        // every field id it sees. They are composites with empty `values`, so without
        // the fieldless filter the baseline would carry thousands of content-free
        // lines and bury the diff it exists to produce.
        val rendered = SchemaShapeBaseline.render(registry(shapeV1))

        assertTrue(rendered.lineSequence().any { it.startsWith("$pinnedId|") }, rendered)
        assertTrue(rendered.lineSequence().none { it.startsWith("$fieldA|") }, rendered)
    }

    @Test
    fun anUnattributableTypeIsJudgedByTheCoreVersion() {
        // No service in the module ⇒ owningServiceOf is null ⇒ the core slot, which
        // `currentVersionVector` fills with TENSHU_STORAGE_FORMAT_VERSION.
        val live = registry(shapeV1, withService = false)

        val line = SchemaShapeBaseline.render(live)
            .lineSequence()
            .single { it.startsWith("$pinnedId|") }

        assertEquals(
            "$pinnedId|${SchemaShapeBaseline.NO_SERVICE}|$TENSHU_STORAGE_FORMAT_VERSION",
            line.split("|", limit = 5).take(3).joinToString("|"),
        )
        assertEquals(emptyList(), baselineOf(live).check(live, expectExhaustive = true))
    }

    @Test
    fun theFingerprintSeparatesEveryPositionalHazard() {
        val base = composite(pinnedId, fields = { string(fieldA); int(fieldB) })

        // Reordered: identical ids, swapped positions — the case a set-based
        // comparison would call equal (the REORDERED_* fixture's whole point).
        assertNotEquals(
            base.shapeFingerprint(),
            composite(pinnedId, fields = { int(fieldB); string(fieldA) }).shapeFingerprint(),
        )
        // Optionality flipped: same ids, same order, different decode plan.
        assertNotEquals(
            base.shapeFingerprint(),
            composite(pinnedId, fields = { string(fieldA); int(fieldB, isOptional = true) })
                .shapeFingerprint(),
        )
        // Field type changed.
        assertNotEquals(
            base.shapeFingerprint(),
            composite(pinnedId, fields = { string(fieldA); string(fieldB) }).shapeFingerprint(),
        )
        // Field appended.
        assertNotEquals(
            base.shapeFingerprint(),
            composite(pinnedId, fields = { string(fieldA); int(fieldB); string("$pinnedId/c") })
                .shapeFingerprint(),
        )
        // And a re-declaration of the same shape is stable.
        assertEquals(
            base.shapeFingerprint(),
            composite(pinnedId, fields = { string(fieldA); int(fieldB) }).shapeFingerprint(),
        )
    }

    @Test
    fun theFingerprintAgreesWithTheChainCheckOnTheFixtureTypes() {
        // The baseline and SchemaMigrationRegistry.verify must judge a schema by the
        // same triple, or a reshape could pass one and fail the other.
        assertEquals(
            THING_AT_V1.structurallyEquals(THING_LIVE),
            THING_AT_V1.shapeFingerprint() == THING_LIVE.shapeFingerprint(),
        )
        assertEquals(
            REORDERED_AT_V1.structurallyEquals(REORDERED_LIVE),
            REORDERED_AT_V1.shapeFingerprint() == REORDERED_LIVE.shapeFingerprint(),
        )
    }

    @Test
    fun parseSkipsCommentsAndBlankLinesAndRejectsMalformedOnes() {
        val parsed = SchemaShapeBaseline.parse(
            """
            # regenerate with: ./gradlew …

            $pinnedId|$THING_SERVICE_ID|3|api|$fieldA@deliberately/wrong
            """.trimIndent()
        )
        val violations = parsed.check(registry(shapeV1, serviceVersion = 3))
        // The pinned shape is deliberately not the live one, so it must be reported —
        // proving parse read the shape column rather than ignoring it, and that the
        // header comment and blank line did not become entries.
        assertTrue(
            violations.any { it is SchemaShapeBaseline.Violation.StaleBaseline && it.typeId == pinnedId },
            violations.toString(),
        )

        assertFailsWith<IllegalArgumentException> {
            SchemaShapeBaseline.parse("$pinnedId|$THING_SERVICE_ID|3")
        }
        assertFailsWith<IllegalArgumentException> {
            SchemaShapeBaseline.parse("$pinnedId|$THING_SERVICE_ID|notAVersion|api|shape")
        }
        assertFailsWith<IllegalArgumentException> {
            SchemaShapeBaseline.parse("$pinnedId|$THING_SERVICE_ID|3|notAClass|shape")
        }
        assertFailsWith<IllegalArgumentException> {
            SchemaShapeBaseline.parse("@open|$pinnedId|$fieldA")
        }
        assertFailsWith<IllegalArgumentException> {
            SchemaShapeBaseline.parse("@service|$THING_SERVICE_ID|1|2")
        }
        assertFailsWith<IllegalArgumentException> {
            SchemaShapeBaseline.parse("@service|$THING_SERVICE_ID|1|two|1")
        }
        assertFailsWith<IllegalArgumentException> {
            SchemaShapeBaseline.parse("@relation|$THING_SERVICE_ID")
        }
    }

    // ── data / API class (core-schema-fence-relaxation.md §3.2) ──────────────────────────────

    private val storedId = "tenshu/test/baseline/stored"

    /** A synced row that embeds [shapeV1], which makes the pinned type data. */
    private val storedRow: CompositeSchema = composite(
        id = storedId,
        traits = listOf(Syncable()),
        fields = { composite("$storedId/embedded", type = shapeV1) },
    )

    private fun registryWith(vararg schemas: CompositeSchema): SchemaRegistry =
        createCoreTestRegistry().apply {
            registerConfig(tModule {
                service(serviceSchema(id = THING_SERVICE_ID, version = 1))
                schemas.forEach { composite(it) }
            })
        }

    @Test
    fun aTypeThatBecomesDataIsReportedWithTheEdgeThatReachesIt() {
        val pinnedAsApi = baselineOf(registryWith(shapeV1))

        val violations = pinnedAsApi.check(registryWith(shapeV1, storedRow))

        val changed = violations.filterIsInstance<SchemaShapeBaseline.Violation.ClassChanged>().single()
        assertEquals(pinnedId, changed.typeId)
        assertEquals(SchemaDataClassification.DataClass.API, changed.pinnedClass)
        assertEquals(SchemaDataClassification.DataClass.DATA, changed.liveClass)
        assertEquals("field $storedId/embedded of $storedId", changed.reachedVia)
        assertTrue(
            formatShapeBaselineFailure(violations, "hint")!!.contains("api → data"),
        )
    }

    @Test
    fun theClassIsPinnedPerType() {
        val rendered = SchemaShapeBaseline.render(registryWith(shapeV1, storedRow))

        assertTrue(rendered.lines().any { it.startsWith("$pinnedId|$THING_SERVICE_ID|1|data|") }, rendered)
        assertTrue(
            SchemaShapeBaseline.render(registryWith(shapeV1))
                .lines().any { it.startsWith("$pinnedId|$THING_SERVICE_ID|1|api|") },
        )
    }

    @Test
    fun aNewOpenFieldOnADataTypeIsReportedUntilItIsPinned() {
        val openRow = composite(
            id = "$storedId/open",
            traits = listOf(Syncable()),
            fields = { composite("$storedId/open/anything", type = Data.Schema) },
        )
        val before = baselineOf(registryWith(shapeV1))
        val live = registryWith(shapeV1, openRow)

        val open = before.check(live)
            .filterIsInstance<SchemaShapeBaseline.Violation.OpenFieldChanged>()
            .single()
        assertEquals("$storedId/open/anything", open.fieldId)
        assertTrue(open.isNew)

        // Regenerated, the field is on record and no longer reported; taken away, it is "gone".
        val after = baselineOf(live)
        assertEquals(emptyList(), after.check(live, expectExhaustive = true))
        assertTrue(
            after.check(registryWith(shapeV1), expectExhaustive = true)
                .any { it is SchemaShapeBaseline.Violation.OpenFieldChanged && !it.isNew },
        )
    }

    @Test
    fun aSlotWithNoBoundFailsAndRegeneratingDoesNotAnswerIt() {
        val unbounded = composite(
            id = "$storedId/unbounded",
            traits = listOf(Syncable()),
            fields = {
                add(
                    Field.create(
                        id = "$storedId/unbounded/slot",
                        type = GenericData.Schema.toType(),
                    )
                )
            },
        )
        val live = registryWith(unbounded)

        // Against a baseline rendered from the very same registry: still a failure.
        val violations = baselineOf(live).check(live)

        assertTrue(violations.any { it is SchemaShapeBaseline.Violation.SlotUnsound }, violations.toString())
    }

    @Test
    fun nothingToReportRendersNoFailureMessage() {
        assertNull(formatShapeBaselineFailure(emptyList(), regenerateHint = "hint"))
    }
}
