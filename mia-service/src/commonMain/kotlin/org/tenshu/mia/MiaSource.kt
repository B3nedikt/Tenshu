package org.tenshu.mia

import org.tenshu.calendar.CalendarService
import org.tenshu.core.file.FileService
import org.tenshu.core.health.HealthService
import org.tenshu.core.place.PlaceService
import org.tenshu.core.timeline.TimelineService
import org.tenshu.inference.InferenceService
import org.tenshu.home.device.HomeDeviceService
import org.tenshu.routine.RoutineService
import org.tenshu.preference.BooleanAdapter
import org.tenshu.preference.Preference
import org.tenshu.preference.PreferenceScope

/**
 * One thing Mia is allowed to read, and the switch that turns it off
 * (`mia-query-layer.md` MQ-D6).
 *
 * ⭐ **The grant applies to Mia itself, not only to future Skills.** `milestones.md` framed
 * "semantic permissions governing exactly what data they can see" as a Skills concern; making
 * the first-party assistant live under it means that when third-party skills arrive post-Rei
 * they slot into a model that already exists and has been exercised — instead of Rei having
 * to invent one for code we do not control. The first consumer of the mechanism is one we can
 * fix.
 *
 * ⚠ **Per service, and the UI must say so plainly.** There is no per-file, per-row or
 * per-property capability in Tenshu (that is the track flagged in `camera-service.md` CD-D8
 * and `ios-first-party-route-1-migration.md` §4). Implying finer control than "Mia may read
 * your Timeline" would be a lie the system cannot enforce.
 *
 * ⚠⚠ **One switch per source, and it covers what Mia may do there too.** MQ-3b added a second,
 * write switch for the calendar; it was removed on 2026-11-19 because it asked twice. Every write
 * already runs only after the user taps MQ-D7's card, which shows the resolved row, so the switch
 * gated nothing the tap did not. Devices and routines never had one. Turning a source off still
 * stops both reading it and acting on it.
 */
enum class MiaSource(
    /** The service this source reads. */
    val serviceId: String,
    /**
     * What the chain's `ServiceTypeReference` actually carries, which is **not** always
     * [serviceId].
     *
     * ⚠⚠ `ServiceRo.serviceRelation` prepends the service's own id, but a *service-to-service*
     * relation like `FileService.defaultFileSystem` puts that **relation's** id in the
     * callstack and no bare service id at all. The validator matches on what is in the chain,
     * so the two are recorded separately here rather than being assumed equal — assuming it
     * refused every MQ-2a source on its first run.
     */
    val chainReferenceId: String,
    /** The switch. Realm-scoped: revoking on the phone revokes everywhere. */
    val preference: Preference<Boolean>,
) {
    FILES(
        serviceId = FileService.ID,
        chainReferenceId = FileService.Relations.DEFAULT_FILE_SYSTEM,
        preference = grant("files"),
    ),
    TIMELINE(
        serviceId = TimelineService.ID,
        chainReferenceId = TimelineService.ID,
        preference = grant("timeline"),
    ),
    FITNESS(
        serviceId = HealthService.ID,
        chainReferenceId = HealthService.ID,
        preference = grant("fitness"),
    ),
    PLACES(
        serviceId = PlaceService.ID,
        chainReferenceId = PlaceService.ID,
        preference = grant("places"),
    ),
    DEVICES(
        serviceId = HomeDeviceService.ID,
        chainReferenceId = HomeDeviceService.ID,
        preference = grant("devices"),
    ),

    /**
     * The user's routines — read to resolve "run my good morning routine" to one row, and fired
     * through `RunRoutineNow` once they confirm (RE-5).
     *
     * ⚠⚠ **Its own grant, not folded into [DEVICES]**, on the [LABELS] precedent. "Mia may see my
     * lamps" and "Mia may run a routine that turns half the house on" are different permissions,
     * and the second is the one a user is likelier to want off. Reusing the devices grant would
     * have made enabling one enable the other silently.
     *
     * ⚠ Read grant only, like [DEVICES]: firing is a *write*, and what stands between an utterance
     * and the house changing is MQ-D7's confirmation cell showing the resolved routine, not a
     * second preference. A routine names itself; a cell that says "Run Good morning" is a better
     * guard than a switch buried in settings.
     */
    ROUTINES(
        serviceId = RoutineService.ID,
        chainReferenceId = RoutineService.ID,
        preference = grant("routines"),
    ),
    /**
     * What models have said about the user's files (IN-4).
     *
     * ⚠⚠ **Its own grant, not folded into `FILES`.** "Mia may read my file names" and "Mia may read
     * what a model thinks is *in* my photos" are different permissions, and the second is the one a
     * user is more likely to want off. Reusing the files grant would have made enabling one enable
     * the other silently.
     *
     * ⚠ Granted by default like every other read source, because the rows only exist at all if the
     * user separately consented to the *inference* that produced them (IN-D3's two switches). A
     * revoked capability writes no labels, so there is nothing here to read.
     */
    LABELS(
        serviceId = InferenceService.ID,
        chainReferenceId = InferenceService.ID,
        preference = grant("labels"),
    ),
    /**
     * Searching photos by **what they look like** — the IN-4b `photosLike` op (MQ-4).
     *
     * ⚠⚠ **A third grant, not a facet of [LABELS].** A label is something a model already wrote
     * down; this runs a model *on demand* against the user's question and ranks their whole photo
     * library against it. "Mia may read the tags on my photos" and "Mia may search my photos by
     * what is in them" are different enough that folding them together would have made enabling
     * the cheap one enable the expensive one.
     *
     * ⚠⚠ **It shares [LABELS]' `chainReferenceId`, and that is the first time two sources have.**
     * The validator's service allowlist is derived from granted sources, so on its own it can no
     * longer tell these two apart — a chain reaching `InferenceService` passes the service check
     * with *either* grant. What separates them is the **op** allowlist, which `policyFor` now
     * narrows per grant. Adding a second source over one service without that would have made this
     * switch decorative.
     *
     * ⚠ Granted by default like every other read source, and for [LABELS]' reason: there is
     * nothing to search unless the user separately consented to the *inference* that produced the
     * vectors (IN-D3's two switches), and a device with no vectors answers "not indexed".
     */
    VISUAL_SEARCH(
        serviceId = InferenceService.ID,
        chainReferenceId = InferenceService.ID,
        preference = grant("visualSearch"),
    ),
    /**
     * Searching **inside documents** — the CS-1 `filesContaining` op (`drive-content-search.md`
     * CS-D9).
     *
     * ⚠⚠ **Its own grant, not folded into [FILES].** "Mia may read my file names" and "Mia may
     * quote what is written inside my files" are different permissions: an answer here carries a
     * passage of the document itself, which no other Mia answer does. Reusing the files grant would
     * have made a user who allowed the first allow the second silently.
     *
     * ⚠⚠ **It shares [LABELS]' and [VISUAL_SEARCH]'s `chainReferenceId`**, so the validator's
     * service check cannot tell the three apart; the **op** allowlist does (`policyFor` drops
     * `filesContaining` when this is revoked). Without that, this switch would be decorative.
     *
     * ⚠ Granted by default, for [VISUAL_SEARCH]'s reason: there is nothing to search unless the user
     * separately turned on "Search inside documents" in Control (CS-D7, off by default) on this
     * device, and a device without it answers `noConsent`, which Mia turns into a sentence naming
     * that switch. Defaulting this one off as well would ask twice for one decision — the double
     * switch MQ-3b's calendar write grant was removed for.
     */
    DOCUMENT_TEXT(
        serviceId = InferenceService.ID,
        chainReferenceId = InferenceService.ID,
        preference = grant("documentText"),
    ),
    CALENDAR(
        serviceId = CalendarService.ID,
        chainReferenceId = CalendarService.ID,
        preference = grant("calendar"),
    );

    companion object
}

/**
 * ⚠⚠ **Granted by default, deliberately.** Mia shipped able to read all five in MQ-1/MQ-2a,
 * so defaulting to revoked would silently break a working assistant on upgrade and present
 * the user with a broken thing to fix rather than a working thing to restrict. MQ-D6's own
 * wording is that `read` is the default. The control is that revocation is one switch away
 * and takes effect on the next question.
 *
 * ⚠ Top-level rather than in the companion: enum entries are initialised **before** the
 * companion object, so a factory living there is uninitialised at exactly the moment every
 * entry needs it.
 */
private fun grant(key: String) = Preference(
    id = "mia.grant.$key",
    scope = PreferenceScope.REALM,
    default = true,
    adapter = BooleanAdapter,
)
