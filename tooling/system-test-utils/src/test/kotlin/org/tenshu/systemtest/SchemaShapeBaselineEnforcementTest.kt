package org.tenshu.systemtest

import org.tenshu.calendar.client.calendarServiceClientModule
import org.tenshu.calendar.common.calendarServiceCommonModule
import org.tenshu.photo.client.photoServiceClientModule
import org.tenshu.photo.common.photoServiceCommonModule
import org.tenshu.contact.client.contactServiceClientModule
import org.tenshu.contact.common.contactServiceCommonModule
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.schema.migration.SchemaShapeBaseline
import org.tenshu.core.common.schema.migration.formatShapeBaselineFailure
import org.tenshu.file.client.fileServiceClientModule
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.health.client.healthServiceClientModule
import org.tenshu.health.common.healthServiceCommonModule
import org.tenshu.home.device.client.homeDeviceServiceClientModule
import org.tenshu.home.device.common.homeDeviceServiceCommonModule
import org.tenshu.mia.client.miaServiceClientModule
import org.tenshu.mia.common.miaServiceCommonModule
import org.tenshu.hub.management.client.hubManagementServiceClientModule
import org.tenshu.hub.management.common.hubManagementServiceCommonModule
import org.tenshu.identity.client.identityServiceClientModule
import org.tenshu.identity.common.identityServiceCommonModule
import org.tenshu.notifications.client.notificationServiceClientModule
import org.tenshu.notifications.common.notificationServiceCommonModule
import org.tenshu.preference.client.preferenceServiceClientModule
import org.tenshu.preference.common.preferenceServiceCommonModule
import org.tenshu.routine.client.routineServiceClientModule
import org.tenshu.routine.common.routineServiceCommonModule
import org.tenshu.sync.client.syncServiceClientModule
import org.tenshu.sync.common.syncServiceCommonModule
import java.io.File
import kotlin.test.Test
import kotlin.test.fail

/**
 * Enforces the E2j-1 shape baseline (`core-schema-evolution.md` §8.9) across the
 * service graph: **a composite whose positional shape changed must have seen a
 * service-version bump.**
 *
 * Composites serialize positionally (§2 fact 1), so a field added, removed,
 * reordered or required/optional-flipped changes how every older reader decodes
 * everything after it. Today House Rule #9's format bump absorbs that with a
 * store wipe; **E2j-2 retires the wipe, and then this check is the only thing
 * between a careless reshape and silent corruption.** It is therefore worth
 * having *before* the flip, not with it.
 *
 * ## The data / API class
 *
 * Each pinned type also carries a class, `data` (stored or synced) or `api` (seen only by the other
 * binary on this device), computed by `SchemaDataClassification`
 * (`core-schema-fence-relaxation.md` §3.2, as built in §3.9 and §3.11). The class decides which of
 * the service's numbers a change owes: a `data` change owes `version` and `apiVersion`, an `api`
 * change owes `apiVersion` only and ⚠⚠ **must not move `version`**, and a reshape in place or a
 * removal also raises `apiFloor`. The failure names the numbers, and regenerating is refused
 * while any are owed. A type that changes class, or a new field of a data type that is typed as a
 * universal base, fails until the file is regenerated, so the change is reviewed. ⚠⚠ A `genericData` slot that is
 * unbounded, names a type no module registers, or sits in a type another type embeds fails and
 * regenerating does not clear it: the classes cannot be trusted until the slot is fixed.
 *
 * ## Why this lives here
 *
 * The check needs the widest registry available, and this module already wires
 * the service graph for the SystemTests. ⚠ **Coverage is that graph, not the
 * whole repo:** `fit`/`timeline`/`logging`/`ingest`/`place`/`map-region`/
 * `storage` schemas are not registered here, so they are not pinned. Widening it
 * means adding those `*-common` modules to this module's dependencies — a build
 * change, deliberately not bundled into this slice. Everything registered below
 * *is* judged exhaustively, including removals.
 *
 * ## Regenerating
 *
 * ```
 * ./gradlew :system-test-utils:test --tests '*SchemaShapeBaselineEnforcementTest*' \
 *     -Dtenshu.schemaBaseline.regenerate=true
 * ```
 *
 * That rewrites the pinned file and **fails on purpose** — a regeneration must
 * never be silently green, because the diff is the review artifact. Read it: for
 * a positional format, "which field moved to which position" is exactly the
 * question a reviewer needs answered.
 */
class SchemaShapeBaselineEnforcementTest {

    private val baselineFile = File("src/test/resources/schema-shape-baseline.txt")

    private val regenerateCommand =
        "./gradlew :system-test-utils:test --tests '*SchemaShapeBaselineEnforcementTest*' " +
            "-Dtenshu.schemaBaseline.regenerate=true"

    @Test
    fun noCompositeChangedShapeWithoutSeeingAVersionBump() {
        val live = serviceGraphRegistry()
        val pinnedText = baselineFile.takeIf { it.exists() }?.readText()

        if (pinnedText == null || System.getProperty("tenshu.schemaBaseline.regenerate") == "true") {
            // ⚠⚠ Regenerating pins whatever is declared, so it must not be a way past the rules:
            // what the old file says is owed is owed before a new file is written.
            val unanswered = pinnedText
                ?.let {
                    SchemaShapeBaseline.parse(it)
                        .check(live, expectExhaustive = true, dataBumpsNoLineShows, classCorrections)
                }
                .orEmpty()
                .filter {
                    it is SchemaShapeBaseline.Violation.NumbersOwed || it is SchemaShapeBaseline.Violation.SlotUnsound
                }
            formatShapeBaselineFailure(
                violations = unanswered,
                regenerateHint = "The baseline was NOT regenerated. Fix the declarations above first.",
            )?.let { fail(it) }

            baselineFile.parentFile.mkdirs()
            baselineFile.writeText(fileHeader + SchemaShapeBaseline.render(live) + "\n")
            fail(
                "Shape baseline written to ${baselineFile.path} (${
                    baselineFile.readLines().count { it.isNotBlank() && !it.startsWith("#") }
                } types). Review the diff — for a positional format the moved field IS the " +
                    "review signal — then re-run without the regenerate flag."
            )
        }

        val violations = SchemaShapeBaseline
            .parse(pinnedText)
            .check(
                live,
                expectExhaustive = true,
                acknowledgedDataBumps = dataBumpsNoLineShows,
                correctedToData = classCorrections,
            )

        formatShapeBaselineFailure(
            violations = violations,
            regenerateHint = "Once every change above is accounted for, regenerate:\n  $regenerateCommand",
        )?.let { fail(it) }
    }

    /**
     * Data bumps the baseline cannot see a reason for, each as
     * `SchemaShapeBaseline.dataBumpKey(serviceId, version)` with a comment saying what stored or
     * synced thing changed: a stored value's meaning, a merger, a slot's bound. Without an entry
     * a `version` bump over unchanged data lines fails, because `version` fences every older
     * device in every realm. Entries stay: the pinned numbers move on and stop reading them.
     */
    private val dataBumpsNoLineShows: Set<String> = emptySet()

    /**
     * Types that were stored or synced all along and were pinned `api` because nothing told the
     * walk (`registerPeerPayload` added after the fact). A type that becomes data otherwise owes
     * a data bump. No byte moved for these, so fencing every older device would be for nothing.
     * ⚠ Remove an entry once the regenerated file pins the type `data`: left in, it would waive
     * the bump if the type ever went `api` and came back.
     */
    private val classCorrections: Set<String> = emptySet()

    private val fileHeader = """
        # Pinned positional shape of every composite in the service graph this module wires.
        # Generated — do not hand-edit. See SchemaShapeBaselineEnforcementTest and
        # docs/proposals/core-schema-evolution.md §8.9 (E2j-1).
        #
        # Format: typeId|serviceId|serviceVersion|class|field@type[?],…   ('?' = optional, '-' = no service)
        # class: data = stored or synced, api = seen only by the other binary on this device
        # (docs/proposals/core-schema-fence-relaxation.md §3.2).
        # @service|serviceId|version|apiVersion|apiFloor   the numbers each service declared when pinned
        # @relation|serviceId|propertyId                   every relation and the service that owns it
        # @open|typeId|fieldId|type                        data fields typed as a universal base
        # A change here owes the numbers the test names: House Rule 9.
        #
        # Regenerate with:
        #   $regenerateCommand

    """.trimIndent() + "\n"

    /**
     * The same module list [org.tenshu.systemtest.di.systemTestProxyModule] registers as
     * `coreSchemaConfigs`, over the core registry. Client modules are included
     * deliberately: op parameter objects are client-serialized composites too
     * (§2 fact 3), so reshaping one breaks old *callers* mid-parse exactly like a
     * stored row breaks old readers.
     */
    private fun serviceGraphRegistry(): SchemaRegistry = createCoreTestRegistry().apply {
        serviceGraphConfigs().forEach { registerConfig(it) }
    }
}
