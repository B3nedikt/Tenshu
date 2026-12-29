package org.tenshu.systemtest

import org.tenshu.core.schema.FenceScope
import org.tenshu.calendar.CalendarService
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.schema.migration.ServiceFenceEligibility
import org.tenshu.core.common.schema.migration.formatFenceEligibilityFailure
import org.tenshu.core.app.AppService
import org.tenshu.core.file.FileService
import org.tenshu.core.file.system.FileSystem
import org.tenshu.core.realmdata.RealmDataService
import org.tenshu.core.notifications.NotificationService
import org.tenshu.preference.PreferenceService
import org.tenshu.identity.IdentityService
import org.tenshu.sync.ScheduleService
import org.tenshu.sync.SyncService
import org.tenshu.sync.TaskService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Holds every service that declares `FenceScope.SERVICE` to the half of that claim a schema walk can
 * check (`core-schema-fence-relaxation.md` §4.7): it is a leaf, so the rest of the realm's rows
 * parse without it. The other half, that nothing misbehaves while its rows lag, is the review in
 * each declaring service's KDoc.
 *
 * Over the same graph as `SchemaShapeBaselineEnforcementTest`, with the same limit: a service
 * this module does not wire is not judged.
 */
class ServiceFenceEligibilityEnforcementTest {

    /**
     * Excluded for what they do with rows as they arrive, which no walk sees (§4.7's table).
     */
    private val realmOnly = mapOf(
        AppService.ID to "grants and registrations are permission rows, enforced as they arrive",
        SyncService.ID to "it owns the block payloads and the rows that steer sync",
        IdentityService.ID to "device, membership and key rows are enforced as they arrive: a revocation set aside is a revocation ignored",
        FileService.ID to "the file tree's ancestor invariant is enforced by a sweeper that deletes, and other services build on its rows",
    )

    private fun live() = createCoreTestRegistry().apply { serviceGraphConfigs().forEach { registerConfig(it) } }

    @Test
    fun everyServiceFencedAloneIsALeaf() {
        formatFenceEligibilityFailure(ServiceFenceEligibility.check(live(), realmOnly))?.let { fail(it) }
    }

    /**
     * Which services are held alone. ⚠ A name is added here with the review its service's KDoc
     * carries (§4.10 is Calendar's), never to make this pass: the walk above checks the shape,
     * and nothing checks that the service's writers stand down while its rows lag.
     * ⚠ A service added here also owes a surface for its hold wherever it has an app. On the web
     * only Calendar has one (`core-schema-fence-relaxation.md` §8.9), and the hub has none.
     */
    @Test
    fun theServicesHeldAloneAreTheReviewedOnes() {
        assertEquals(
            setOf(CalendarService.ID),
            live().serviceSchemas().filter { it.fenceScope == FenceScope.SERVICE }.map { it.id.get() }.toSet(),
        )
    }

    /**
     * The walk's verdict on the services that are not leaves, pinned so that the check cannot go
     * quiet: if it stopped finding these, a `FenceScope.SERVICE` on one of them would pass for nothing.
     * Each is refused by its shape alone, before `realmOnly` is consulted. ⚠ Identity is not in
     * the set: by shape it is a leaf, and only `realmOnly` keeps it from being held.
     *
     * Four are here for sharing a module and nothing else: realm data (with the app service), the
     * file system (with the file service), and the schedule and task services (with sync).
     */
    @Test
    fun theServicesTheRestOfTheRealmStandsOnAreNotLeaves() {
        val live = live()
        val notLeaves = live.serviceSchemas().map { it.id.get() }.distinct()
            .filter { ServiceFenceEligibility.problemsFor(live, it).isNotEmpty() }
            .toSet()

        assertEquals(
            setOf(
                AppService.ID,
                FileService.ID,
                FileSystem.ID,
                NotificationService.ID,
                PreferenceService.ID,
                RealmDataService.ID,
                ScheduleService.ID,
                SyncService.ID,
                TaskService.ID,
            ),
            notLeaves,
        )
    }
}
