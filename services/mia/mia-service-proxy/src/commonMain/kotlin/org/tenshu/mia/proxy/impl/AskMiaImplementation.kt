package org.tenshu.mia.proxy.impl

import kotlinx.datetime.TimeZone
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.core.dataFactory
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.optionalFieldValue
import org.tenshu.core.entity.get
import org.tenshu.core.file.CapturedPhoto
import org.tenshu.core.file.CreatedAt
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.isTrashedPath
import org.tenshu.core.get
import org.tenshu.core.toTString
import org.tenshu.core.number.TInteger
import org.tenshu.mia.AskMia
import org.tenshu.mia.proxy.MiaDocumentSearchHome
import org.tenshu.mia.proxy.MiaPhotoSearchHome
import kotlinx.datetime.LocalDateTime
import org.tenshu.calendar.ResolvedEventOccurrence
import org.tenshu.mia.MiaAction
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.mia.MiaSource
import org.tenshu.routine.Routine
import org.tenshu.routine.RoutineService
import org.tenshu.mia.MiaAnswer
import org.tenshu.calendar.SaveEvent
import org.tenshu.routine.RunRoutineNow
import org.tenshu.home.device.IssueDeviceCommand
import org.tenshu.mia.plan.Choice
import org.tenshu.mia.plan.ClarifyReason
import org.tenshu.mia.MiaClarification
import org.tenshu.mia.MiaChoice
import org.tenshu.core.health.Workout
import org.tenshu.calendar.Event
import org.tenshu.calendar.EventOverride
import org.tenshu.calendar.common.recurrence.OccurrenceId
import org.tenshu.core.place.Place
import org.tenshu.inference.ClassifyIntent
import org.tenshu.inference.ContentSearchUnavailable
import org.tenshu.inference.FileTextMatch
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant
import org.tenshu.inference.DocumentFacts
import org.tenshu.core.file.ContentHash
import org.tenshu.core.money.CurrencyCode
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.AmountMention
import org.tenshu.inference.IntentCandidate
import org.tenshu.inference.IntentChoice
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.SemanticSearchUnavailable
import org.tenshu.inference.SimilarPhoto
import org.tenshu.inference.INDEX_MARKER_LABEL
import org.tenshu.core.timeline.Moment
import org.tenshu.home.device.HomeDevice
import org.tenshu.mia.MiaHit
import org.tenshu.mia.plan.MiaActionOffer
import org.tenshu.mia.plan.MiaIntent
import org.tenshu.mia.plan.QueryPlan
import org.tenshu.mia.plan.QueryPlanner
import org.tenshu.mia.proxy.MiaActionRegistry
import org.tenshu.mia.proxy.MiaChainValidator
import org.tenshu.mia.proxy.CalendarSlots
import org.tenshu.mia.proxy.PendingMiaAction
import org.tenshu.mia.proxy.dispatchOperationForResult
import org.tenshu.mia.proxy.QueryPlanLowering
import org.tenshu.mia.proxy.readMiaGrants

/**
 * The whole turn, in the order the pipeline reads (`mia-query-layer.md` §1):
 *
 * ```
 * utterance --planner--> QueryPlan --lowering--> callstack --validator--> execute --> MiaAnswer
 * ```
 *
 * Each stage is separately testable and separately replaceable — which is the point of
 * the shape rather than a side effect of it. A model arrives at stage one (MQ-5) and
 * meets stages three onward unchanged.
 *
 * ⚠ **Every failure below produces a typed answer, never a bare error.** A refusal that
 * arrives as `error/internal` is indistinguishable from a broken proxy, and the chat
 * surface has no way to say anything useful about it. The three verdicts on [MiaAnswer]
 * exist so "I did not understand", "I understood and found nothing" and "I could not
 * look" stay three different sentences.
 */
internal class AskMiaImplementation(
    private val actions: MiaActionRegistry,
    private val actionOffer: MiaActionOffer,
    /** Which app the photo refusals name (§1.8). */
    private val photoSearch: MiaPhotoSearchHome,
    private val newToken: () -> String,
    /** Which switch the document refusals name (`drive-content-search.md` §27.6). */
    private val documentSearch: MiaDocumentSearchHome = MiaDocumentSearchHome.CONTROL,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val utterance = (params?.get(AskMia.Params.UTTERANCE) as? TString)?.get().orEmpty()
        val nowMs = (params?.get(AskMia.Params.NOW_EPOCH_MS) as? TInteger)?.get() ?: 0L
        val zoneId = (params?.get(AskMia.Params.TIME_ZONE_ID) as? TString)?.get().orEmpty()
        return answerUtterance(sessionContext, implementationFactory, utterance, nowMs, zoneId) as T
    }

    /**
     * Plans [utterance] and answers it. ⚠ Shared with `replyToMia`, which comes here for a reply
     * that is not an answer to its question (§25, CL-D5): it is planned exactly as a new `askMia`.
     */
    internal suspend fun answerUtterance(
        sessionContext: SessionContext,
        implementationFactory: OperationImplementationFactory,
        utterance: String,
        nowMs: Long,
        zoneId: String,
    ): MiaAnswer {
        val granted = sessionContext.readMiaGrants()
        val plan = planFor(
            sessionContext = sessionContext,
            implementationFactory = implementationFactory,
            utterance = utterance,
            nowMs = nowMs,
            zone = zoneOf(zoneId),
            granted = granted,
        )
        return answerPlan(sessionContext, implementationFactory, plan, granted, zoneId)
    }

    /**
     * Answers a plan, however it was reached. ⚠ Shared with `replyToMia`, which comes here with the
     * command a reply completed (§25): from this point it is the same plan `askMia` would have had.
     */
    internal suspend fun answerPlan(
        sessionContext: SessionContext,
        implementationFactory: OperationImplementationFactory,
        plan: QueryPlan,
        granted: Set<MiaSource>,
        zoneId: String,
    ): MiaAnswer {
        val context = sessionContext.context

        // ⚠⚠ NOT `ANSWERED`: nothing was searched, and an empty `ANSWERED` renders as "… —
        // nothing matched." (§14.1). `NO_MATCH` is the verdict the neighbouring refusals use for
        // "understood, and not going to" — the write grant, a suspended routine.
        if (plan is QueryPlan.ActionWithheld || plan is QueryPlan.Dismissed) {
            return answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, plan.explanation)
        }

        // §25: a question back, held under a single-use token until the reply comes.
        if (plan is QueryPlan.Clarify) {
            return clarification(sessionContext, plan)
        }

        // MQ-D4a: a write never lowers, so it is settled before the chain path.
        if (plan is QueryPlan.CreateEvent) {
            return eventConfirmation(sessionContext, plan, zoneOf(zoneId))
        }
        // RE-5, same rule: the name resolution is a direct row read, not a chain.
        if (plan is QueryPlan.RunRoutine) {
            return routineConfirmation(sessionContext, plan, granted)
        }

        val callstack = QueryPlanLowering(context).lower(plan)
            ?: return answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, plan.explanation)

        when (val verdict = MiaChainValidator.validate(callstack, QueryPlanLowering.policyFor(granted))) {
            is MiaChainValidator.Verdict.Refused -> {
                // ⚠ Named, because in v1 this line means the *planner* emitted something
                // the policy forbids — a bug on our side, not a user error. It should
                // never appear; if it does, it is the most interesting line in the log.
                println("Mia: chain refused by the validator — ${verdict.reason}")
                return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)
            }

            MiaChainValidator.Verdict.Allowed -> Unit
        }

        val task = context.dataFactory().createList<Data>(callstack)
        val result = LocalTaskExecutor(sessionContext).executeAsync(task)

        // ⭐ Track A stage two: the chain above resolved WHERE, not what. It needs the raw
        // `Place` rows (their coordinates), which `MiaHit` deliberately does not carry.
        if (plan is QueryPlan.FindPhotosAtPlace && result is TResult.Success<*>) {
            return photosAtPlace(sessionContext, plan, granted, result.value as? Data)
        }

        // ⭐ Track B: the same join, reading moments instead of photos.
        if (plan is QueryPlan.RecallAtPlace && result is TResult.Success<*>) {
            return recallAtPlace(sessionContext, plan, granted, result.value as? Data)
        }

        // ⭐ A4: the documents that mention it, then the amounts on them, added up per currency.
        // ⚠ Only on success: a refusal of the search falls through to the shared handling below,
        // which turns each `ContentSearchUnavailable` reason into its sentence.
        if (plan is QueryPlan.SumPaid && result is TResult.Success<*>) {
            return sumPaid(sessionContext, plan, granted, result.value as? Data, zoneOf(zoneId))
        }

        // ⭐ The calendar read: one op call, and the occurrences come back resolved (§15.1).
        if (plan is QueryPlan.QueryCalendar && result is TResult.Success<*>) {
            return queryCalendar(sessionContext, plan, result.value as? Data)
        }

        val hits = when (result) {
            // ⚠⚠ P0g: a label or visual-search row names a path, and nothing deletes it when the
            // file goes — so those two plans are cited only once the file plane says the path is
            // live. `null` is "could not look", never "nothing matched" (§18).
            // ⚠⚠ CS-D9: a text hit is checked the same way. The op already drops a path whose
            // content changed since it was indexed, but Mia cites only what ITS existence read saw —
            // one rule for every derived row, rather than trusting each producer's own filter.
            is TResult.Success<*> if plan is QueryPlan.FindPhotosOfLabel || plan is QueryPlan.FindPhotosLike ||
                plan is QueryPlan.FindFilesContaining ->
                liveCitations(sessionContext, plan, granted, result.value as? Data)
                    ?: return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)

            is TResult.Success<*> -> hitsOf(sessionContext, result.value as? Data)
            else -> {
                val error = (result as? TResult.Failure<*>)?.error
                // ⚠⚠ MQ-4: the ONE failure a user can act on. IN-4b made `photosLike` throw rather
                // than return an empty list precisely so "semantic search is switched off" would
                // not arrive looking like "you have no photos of that — and flattening it into the
                // generic line here would have thrown that away one layer above where it was
                // earned. The reasons are separated because they need different responses.
                (error as? SemanticSearchUnavailable)?.let {
                    return answer(
                        sessionContext,
                        MiaAnswer.VERDICT_UNAVAILABLE,
                        semanticUnavailableText(it.reason.get(), photoSearch),
                    )
                }
                // ⚠⚠ CS-D9, the same rule: each reason the document index refuses for is a sentence,
                // never an empty `ANSWERED` (§14.1) — "nothing mentions that" would be a claim about
                // documents nobody searched.
                (error as? ContentSearchUnavailable)?.let {
                    return answer(
                        sessionContext,
                        MiaAnswer.VERDICT_UNAVAILABLE,
                        contentSearchUnavailableText(it.reason.get(), documentSearch),
                    )
                }
                println("Mia: chain execution failed for plan ${plan::class.simpleName} — $error")
                return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)
            }
        }

        // MQ-D7: a mutating plan stops here. The chain above RESOLVED which device the user
        // meant — a read — and what comes back is something to tap, not something done.
        if (plan is QueryPlan.ControlDevice) {
            if (plan.level == null) return confirmation(sessionContext, plan, hits)
            // ⚠⚠ A level only goes to a device that has one. A plug told to `setLevel` would refuse
            // on the hub, after the user had confirmed, so the devices without the capability are
            // dropped here and a match with none says so before any card is shown.
            val dimmable = ((result as? TResult.Success<*>)?.value as? TList<*>)?.toList().orEmpty()
                .filterIsInstance<HomeDevice>()
                .filter { HomeDevice.CAP_LEVEL in it.capabilities() }
                .mapTo(mutableSetOf()) { it.deviceId.get() }
            val levelled = hits.filter { it.deviceKey() in dimmable }
            // ⚠ The chain searched only dimmable devices, so an empty answer may still name real
            // devices that cannot dim. One plain name read tells "can't be dimmed" from "no such
            // device", rather than calling a plug that exists unknown.
            if (levelled.isEmpty() && anyDeviceNamed(sessionContext, plan.text, granted)) {
                return answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, "“${plan.text}” can't be dimmed.")
            }
            return confirmation(sessionContext, plan, levelled)
        }

        return answer(sessionContext, MiaAnswer.VERDICT_ANSWERED, plan.explanation, hits)
    }

    /**
     * Stage two of the place join: photos near the places stage one found.
     *
     * ⚠⚠ **Searches around EVERY matching place, not just the best one.** "Munich" legitimately
     * matches several rows — a venue, a station, a district — and picking one would silently
     * answer about a corner of the city. Results are merged and de-duplicated by path.
     *
     * ⚠ The radius is deliberately generous ([PLACE_RADIUS_M]) and the same for every place:
     * `Place.accuracyM` describes how precisely the *dwell* was located, not how large the venue
     * is, so scaling by it would make a poor indoor fix search a wider area than a clean one —
     * exactly backwards.
     */
    private suspend fun photosAtPlace(
        sessionContext: SessionContext,
        plan: QueryPlan.FindPhotosAtPlace,
        granted: Set<MiaSource>,
        placeRows: Data?,
    ): MiaAnswer = placeJoin(
        sessionContext = sessionContext,
        granted = granted,
        placeRows = placeRows,
        limit = plan.limit,
        unknownPlace = "I don't know a place called \u201C${plan.text}\u201D, so I can't tell " +
            "which photos were taken there.",
        // ⚠ Names the places it searched AROUND rather than implying it swept a city — the
        // honest description of what this actually did.
        explanation = { places -> "${plan.explanation} (near ${places.joinToString(", ")})" },
        stageTwo = { lowering, place ->
            lowering.lowerPhotosNear(
                latE7 = place.latE7.get(),
                lngE7 = place.lngE7.get(),
                radiusM = PLACE_RADIUS_M,
                limit = plan.limit,
            )
        },
    )

    /**
     * "What did I do in Paris" / "when was I last at the gym" (TB-D5).
     *
     * ⚠⚠ **Recency is re-established across places.** Each place's chain returns its own moments
     * newest-first, but "when was I *last* there" has one true answer across all of them — so the
     * merged list is re-sorted by time before the limit bites. Taking the first row of a
     * concatenation would answer about whichever place happened to resolve first.
     */
    private suspend fun recallAtPlace(
        sessionContext: SessionContext,
        plan: QueryPlan.RecallAtPlace,
        granted: Set<MiaSource>,
        placeRows: Data?,
    ): MiaAnswer = placeJoin(
        sessionContext = sessionContext,
        granted = granted,
        placeRows = placeRows,
        limit = plan.limit,
        unknownPlace = "I don't know a place called \u201C${plan.text}\u201D, so I can't tell " +
            "you when you were there.",
        explanation = { places -> "${plan.explanation} (${places.joinToString(", ")})" },
        newestFirst = true,
        stageTwo = { lowering, place ->
            lowering.lowerMomentsAtPlace(place.placeId.get(), plan.limit)
        },
    )

    /**
     * The **place join**, shared by both of its users: stage one's rows in, stage two's citations
     * out (`mia-query-layer.md` §12.1).
     *
     * ⚠⚠ **Searches around EVERY matching place, not just the best one.** One name legitimately
     * matches several rows — a venue, a station, a district — and picking one would silently
     * answer about a corner of the city. Results merge and de-duplicate by reference.
     *
     * ⚠ Stage two is validated too. A second chain is not a second trust boundary.
     *
     * ⚠ An unknown name is ANSWERED, not refused, and says so: "I found nothing" and "I don't
     * know that place" are different answers, and conflating them is what makes an assistant feel
     * like it is lying.
     */
    private suspend fun placeJoin(
        sessionContext: SessionContext,
        granted: Set<MiaSource>,
        placeRows: Data?,
        limit: Int,
        unknownPlace: String,
        explanation: (List<String>) -> String,
        newestFirst: Boolean = false,
        stageTwo: (QueryPlanLowering, Place) -> List<Data>,
    ): MiaAnswer {
        val places = (placeRows as? TList<*>)?.toList().orEmpty().filterIsInstance<Place>()
        if (places.isEmpty()) {
            // ⚠⚠ **NOT `ANSWERED`, which is what shipped and what §14.1 caught on a device.**
            // Stage one resolved no place, so stage two never ran and nothing was searched — this
            // is "I could not look", and an `ANSWERED` with no hits means "I looked and there is
            // nothing". The UI renders the difference: `TenshuConversationRepository` appends
            // " — nothing matched." to an empty `ANSWERED`, which turned this refusal into
            // *"I don't know a place called “paris” … — nothing matched."* — the exact conflation
            // §12.2 rejects, assembled from two layers that were each individually right.
            //
            // ⚠ `NO_MATCH` rather than `UNAVAILABLE` because this is a *resolution* refusal, the
            // same shape as "I couldn't find a device called X" and "I don't know which calendar
            // to use". `UNAVAILABLE` stays what it is elsewhere in this file: the validator said
            // no, or execution failed.
            return answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, unknownPlace)
        }

        val lowering = QueryPlanLowering(sessionContext.context)
        val executor = LocalTaskExecutor(sessionContext)
        val policy = QueryPlanLowering.policyFor(granted)
        val byReference = linkedMapOf<String, MiaHit>()

        for (place in places) {
            val callstack = stageTwo(lowering, place)
            if (MiaChainValidator.validate(callstack, policy) !is MiaChainValidator.Verdict.Allowed) {
                continue
            }
            val task = sessionContext.context.dataFactory().createList<Data>(callstack)
            val result = executor.executeAsync(task)
            if (result !is TResult.Success<*>) continue
            hitsOf(sessionContext, result.value as? Data).forEach { hit ->
                // ⚠ `getOrPut`, not `putIfAbsent`: the latter is a JVM-only extension over
                // `java.util.Map` and does not resolve on Kotlin/JS, which is a compile error in a
                // `commonMain` file. Same first-wins semantics — the value is non-null, so the two
                // differ only in what they return, and neither return is read.
                byReference.getOrPut(hit.dedupeKey()) { hit }
            }
            // ⚠ Only safe to stop early when the order is per-place. A recency question has to
            // see every place's answer before it knows which one is the latest.
            if (!newestFirst && byReference.size >= limit) break
        }

        val found = byReference.values.toList()
            .let { hits -> if (newestFirst) hits.sortedByDescending { it.at.get() } else hits }
            .take(limit)

        return answer(
            sessionContext,
            MiaAnswer.VERDICT_ANSWERED,
            explanation(places.take(3).map { it.label.get() }),
            found,
        )
    }

    /**
     * The plan for this turn: **the grammar, unless a model has an opinion** (MQ-5, §16).
     *
     * ⭐⭐ **The deterministic planner runs either way, and that is the design rather than a
     * safeguard bolted on.** MQ-D9 requires every intent to keep working with the model off, so the
     * grammar cannot become a fallback that is only exercised when something breaks — it is the
     * answer, and the model's contribution is to *override* it when it recognises a question the
     * vocabulary missed. A model that is absent, unconsented, silent, or wrong about what the
     * sentence contains changes nothing the user sees.
     *
     * ⚠⚠ **Only consulted for the two plans that mean "I could not place this"** — see
     * [isSecondGuessable]. Asking on every turn would let a model's opinion beat a working parse
     * ("photos from last summer" is *already* answered correctly) and would spend an inference run
     * per question to change nothing.
     *
     * ⚠ No `println` on the model path and no marker in the answer: what the user is shown is the
     * plan's own explanation, which already says what was searched (MQ-D3). A sentence about which
     * planner ran would be about us, not about their question.
     */
    private suspend fun planFor(
        sessionContext: SessionContext,
        implementationFactory: OperationImplementationFactory,
        utterance: String,
        nowMs: Long,
        zone: TimeZone,
        granted: Set<MiaSource>,
    ): QueryPlan {
        val deterministic = QueryPlanner.plan(utterance, nowMs, zone, actionOffer, granted)
        if (!isSecondGuessable(deterministic)) return deterministic

        val chosen = classifyIntent(sessionContext, implementationFactory, utterance)
            ?: return deterministic

        // ⚠ `planForIntent` returns null when the utterance cannot fill the intent the model
        // chose — a wrong guess — and the grammar's own answer stands.
        return QueryPlanner.planForIntent(utterance, nowMs, zone, chosen, granted) ?: deterministic
    }

    /**
     * The two plans a model is allowed to overrule, and nothing else (§16.3).
     *
     * ⭐⭐ **Both mean the same thing — "the vocabulary did not place this sentence" — and this
     * track has measured what that costs.** [QueryPlan.NoMatch] says so honestly. The catch-all
     * file-name arm says nothing at all: it is where "my runs last week" (§14.4) and "what is on my
     * calendar tomorrow" (§14.5) each ended up, answered confidently and wrongly, because any
     * leftover text becomes a filename search. Those are exactly the sentences worth a second
     * opinion, and every *other* plan was reached through a positive signal — a photo word, a
     * device noun, an anchored place, a time window — which a model has no business overturning.
     *
     * ⚠ A quoted phrase or an explicit "file"/"document" is a positive signal, so `viaCatchAll` is
     * false there and those searches stand.
     */
    /**
     * ⚠⚠ Whether a reply that answered no open question still reads as a question of its own
     * (§25.14). One the grammar can only answer with the catch-all or a no-match — "kitchen" to
     * *"Which “bulb” did you mean?"* — is a missed answer, and planned as a new question it became
     * a file search for "kitchen". The caller asks again instead.
     *
     * ⚠⚠ Read with every source granted: [QueryPlanner.plan] turns a question about a source that is
     * switched off into a `NoMatch`, and that is a recognised question, not a missed answer. It is
     * answered, grants and all, by `answerUtterance` (Codex review).
     */
    internal fun readsAsANewQuestion(utterance: String, nowMs: Long, zoneId: String): Boolean =
        !isSecondGuessable(QueryPlanner.plan(utterance, nowMs, zoneOf(zoneId), actionOffer))

    private fun isSecondGuessable(plan: QueryPlan): Boolean = when (plan) {
        // ⚠ Not a refusal the grammar made on purpose (`final`): a revoked source or a question
        // with nothing to search for is an answer, and a model's second opinion would replace it.
        is QueryPlan.NoMatch -> !plan.final
        is QueryPlan.FindFilesNamed -> plan.viaCatchAll
        else -> false
    }

    /**
     * Ask `:inference-service` which intent this is, or `null` for "no opinion".
     *
     * ⚠⚠ **A direct dispatch, because there is no plan yet to lower.** Every other cross-service
     * read on this track rides a validated chain — but a chain is what a *plan* compiles to, and
     * this call is what produces the plan, so the chain path is not available by construction. It
     * is the same shape as MQ-3a/3b's direct calls, through the same helper, for the same reason:
     * a direct call has to know the implementation's kind and guessing has cost this track twice.
     *
     * ⚠ Failure of any sort — absent op, thrown error, empty result, an id we do not recognise —
     * is `null`. There is nothing here a user could act on, so there is nothing to report.
     */
    private suspend fun classifyIntent(
        sessionContext: SessionContext,
        implementationFactory: OperationImplementationFactory,
        utterance: String,
    ): MiaIntent? {
        val context = sessionContext.context
        val candidates = MiaIntent.selectable.map {
            IntentCandidate.create(context = context, intentId = it.id, description = it.description)
        }

        val result = runCatchingCancellable {
            dispatchOperationForResult(
                operationId = ClassifyIntent.ID,
                sessionContext = sessionContext,
                implementationFactory = implementationFactory,
                params = mapOf(
                    ClassifyIntent.Params.UTTERANCE to utterance.toTString(context),
                    ClassifyIntent.Params.CANDIDATES to
                        context.dataFactory().createList<Data>(candidates),
                ),
            )
        }.getOrNull()

        val chosenId = (result as? TList<*>)?.toList().orEmpty()
            .filterIsInstance<IntentChoice>()
            .firstOrNull()
            ?.intentId?.get()
            ?: return null

        // ⚠⚠ Checked again on this side — and **no test can tell this line from a no-op**, which is
        // worth stating rather than leaving for someone to discover. Both checks read the same
        // candidate list, so an id the op would accept is always one `byId` resolves; deleting this
        // line keeps every test green (measured). It stays because the two checks stop being
        // redundant the moment anything else calls that op with a different list, and a boundary
        // that depends on a *caller elsewhere* being careful is not one.
        return MiaIntent.byId(chosenId)
    }

    /**
     * The calendar read (§15) — **occurrences in, occurrences out**.
     *
     * ⭐⭐ **The expansion is no longer here.** It used to be: two unfiltered chains (series, then
     * overrides) and an `OccurrenceResolver` fold in this method, capped at 200 *series* by the
     * validator's row ceiling — with no safe order to cap by, because a series stores its **first**
     * occurrence, so any "keep the newest" drops the old weekly meeting that still happens
     * tomorrow (§15.1). `queryOccurrences` moved the scan behind the calendar's own op, where it
     * needs no chain bound, and this method reads the answer.
     *
     * ⚠ The *resolver* did not move — it is still `:calendar-service-common`'s, still the same code
     * the Calendar app and the reminder scheduler fold with, so an agenda in Mia and an agenda in
     * Calendar cannot disagree about what recurs. What went away is Mia's copy of the plumbing
     * around it, including the override read whose failure this method used to have to survive.
     */
    private fun queryCalendar(
        sessionContext: SessionContext,
        plan: QueryPlan.QueryCalendar,
        occurrenceRows: Data?,
    ): MiaAnswer {
        val occurrences = (occurrenceRows as? TList<*>)?.toList().orEmpty()
            .filterIsInstance<ResolvedEventOccurrence>()

        // ⚠⚠ The chain asked for ONE more than this, so a full page here is a FACT that more
        // exist rather than a guess. The old code compared `size >= cap` and therefore claimed
        // "there may be more" at exactly the cap, when there were not.
        val saturated = occurrences.size > plan.limit

        val hits = occurrences.take(plan.limit).map { occurrence ->
            MiaHit.create(
                context = sessionContext.context,
                // ⭐ The OCCURRENCE, not the series — §15.6's open item, closed. A
                // `CompositeEntityDataId` carries `(eventId, recurrenceId)` as two parts, so the
                // tap lands on the instance the user was shown rather than on the series' first
                // occurrence years ago. This is the case CO-D5 deleted the `locator` parameter for.
                target = OccurrenceId.create(
                    context = sessionContext.context,
                    eventId = occurrence.eventId.get(),
                    recurrenceId = occurrence.recurrenceId.get(),
                ),
                title = occurrence.title.get(),
                subtitle = occurrenceSubtitle(occurrence),
                atMs = 0L,
            )
        }

        return answer(
            sessionContext,
            MiaAnswer.VERDICT_ANSWERED,
            // ⚠⚠ Saturation is SAID, not hidden — a long agenda served in the confident voice of
            // a complete one is the failure §15.1 named. ⚠ It is now a genuinely rare case: the
            // cap is on occurrences *in the window*, not on series in the realm.
            if (saturated) {
                "${plan.explanation} (the first ${plan.limit}; there are more)"
            } else {
                plan.explanation
            },
            hits,
        )
    }

    /**
     * "09:00–09:30" — or "All day", which has no times to show.
     *
     * ⚠ Unlocalised, like MQ-3b's confirmation cell: the same ADR-0016 debt, in the same place,
     * and worth fixing in one pass rather than half of one.
     */
    private fun occurrenceSubtitle(occurrence: ResolvedEventOccurrence): String {
        if (occurrence.allDay.get()) return "All day"
        // ⚠ The wire carries ISO local date-times as strings, so the two fields are parsed here
        // rather than arriving typed. An unparseable value degrades to no time shown rather than
        // failing the whole agenda — a row with a missing time is legible; a missing agenda is not.
        val start = parseLocalDateTimeOrNull(occurrence.startLocal.get()) ?: return ""
        val end = parseLocalDateTimeOrNull(occurrence.endLocal.get()) ?: return ""
        return "${twoDigits(start.hour)}:${twoDigits(start.minute)}–" +
            "${twoDigits(end.hour)}:${twoDigits(end.minute)}"
    }

    private fun twoDigits(value: Int): String = value.toString().padStart(2, '0')

    private fun parseLocalDateTimeOrNull(value: String): LocalDateTime? =
        runCatching { LocalDateTime.parse(value) }.getOrNull()

    /**
     * Resolves an event down to the row that will exist, and asks (MQ-D4a + MQ-D7).
     *
     * ⚠⚠ **The write grant is checked here, not in the planner.** The planner's grant check
     * covers *reading* a source; writing is a second question with its own switch, and the
     * refusal has to say which one is missing — "I can read your calendar but I'm not allowed
     * to add to it" is actionable where a generic no is not.
     */
    private fun eventConfirmation(
        sessionContext: SessionContext,
        plan: QueryPlan.CreateEvent,
        zone: TimeZone,
    ): MiaAnswer {
        // ⚠ The calendar grant, read again here: a reply can complete an event after the user
        // turned Calendar off, and that revocation must hold. There is no separate write switch
        // (removed 2026-11-19): MQ-D7's card, showing the resolved row, is the gate for a write.
        if (MiaSource.CALENDAR !in sessionContext.readMiaGrants()) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I'm not allowed to use your calendar. You can turn that back on in Mia's settings.",
            )
        }

        // ⚠ Refuse BEFORE showing a confirmation. `SaveEvent` throws when no default calendar
        // is set, and a cell whose button is guaranteed to fail is worse than an honest no.
        val calendar = CalendarSlots.defaultCalendar(sessionContext)
            ?: return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I don't know which calendar to use. Set a default one in Calendar first.",
            )

        val end = CalendarSlots.impliedEnd(
            start = plan.startLocal,
            minutes = CalendarSlots.defaultDurationMinutes(sessionContext),
            zone = zone,
        )
        val token = newToken()
        actions.put(
            token = token,
            action = PendingMiaAction.Event(
                title = plan.title,
                startLocal = plan.startLocal.toString(),
                endLocal = end.toString(),
                calendarId = calendar.first,
                calendarName = calendar.second,
                timeZoneId = zone.id,
            ),
        )

        // ⭐ CL-D6: a bare hour's other half is offered on the card as one tap. The card's token also
        // holds a clarification for the start, so the tap is an ordinary `replyToMia`, which
        // re-resolves, mints a new card and spends this one.
        val alternatives = plan.alternativeStart?.let { alt ->
            val choice = Choice(label = "${clock(alt)} instead?", reply = alt.toString())
            actions.putAlternative(
                token,
                QueryPlan.Clarify(
                    op = SaveEvent.ID,
                    heard = mapOf(SaveEvent.Params.TITLE to plan.title, SaveEvent.Params.START_LOCAL to plan.startLocal),
                    param = SaveEvent.Params.START_LOCAL,
                    reason = ClarifyReason.AMBIGUOUS,
                    choices = listOf(choice),
                    day = plan.startLocal.date,
                    explanation = plan.explanation,
                ),
            )
            listOf(MiaChoice.create(sessionContext.context, label = choice.label, reply = choice.reply))
        }.orEmpty()

        return answer(
            sessionContext = sessionContext,
            verdict = MiaAnswer.VERDICT_CONFIRM,
            explanation = plan.explanation,
            action = MiaAction.create(
                context = sessionContext.context,
                token = token,
                alternatives = alternatives,
                title = plan.title,
                // ⚠⚠ The RESOLVED row: when it starts, when it ends, and which calendar —
                // never the partial utterance. Letting the defaults land unseen is the failure
                // MQ-D7's write clause exists to prevent. ⚠ No reminder is named because
                // `SaveEvent` attaches none.
                detail = "${describe(plan.startLocal)} – ${describe(end)} · ${calendar.second}",
            ),
        )
    }

    /**
     * Turns "run my good morning routine" into something to tap — or into an honest refusal
     * (`routines-engine.md` RE-5).
     *
     * ⚠⚠ **Never guesses between candidates**, the rule `confirmation` follows for devices and for
     * the same reason: two routines matching "evening" is exactly where a keyword router picks one
     * and is confidently wrong, and the cost is a house that changes. Several matches name them and
     * ask; one match confirms.
     *
     * ⚠⚠ **Refuses BEFORE showing a cell when the routine is suspended.** `RunRoutineNow` honours
     * `STATE_SUSPENDED` and would refuse, so offering a button guaranteed to fail is worse than an
     * honest no — the rule `eventConfirmation` established for a missing default calendar.
     *
     * ⚠ A *disabled* routine still runs, deliberately: `RunRoutineNow` ignores `enabled` because
     * running one on purpose is how you test it while authoring. The cell says so rather than
     * hiding it, since "off" on the Automations tab and "ran anyway" would otherwise look like a
     * contradiction.
     */
    private fun routineConfirmation(
        sessionContext: SessionContext,
        plan: QueryPlan.RunRoutine,
        granted: Set<MiaSource>,
    ): MiaAnswer {
        if (MiaSource.ROUTINES !in granted) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I'm not allowed to see your routines. You can turn that back on in Mia's settings.",
            )
        }

        val needle = plan.text.trim()
        val matches = routines(sessionContext)
            .filter { it.name.contains(needle, ignoreCase = true) }

        return when (matches.size) {
            0 -> answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I couldn't find a routine called \u201C$needle\u201D.",
            )

            1 -> routineCard(sessionContext, matches.single(), plan.explanation)

            // ⭐ §25, CL-3: several routines match, so ask which, with one chip per candidate.
            // The reply is read against these candidates only, never against the realm.
            else -> clarification(
                sessionContext,
                QueryPlan.Clarify(
                    op = RunRoutineNow.ID,
                    heard = emptyMap(),
                    param = RunRoutineNow.Params.ROUTINE_ID,
                    reason = ClarifyReason.AMBIGUOUS,
                    choices = matches.map { Choice(label = it.name, reply = CANDIDATE_PREFIX + it.routineId) },
                    explanation = "Which routine did you mean?",
                ),
            )
        }
    }

    /**
     * The card for one resolved routine (RE-5), or the honest refusal when it is suspended.
     *
     * ⚠⚠ **Refuses BEFORE showing a cell when the routine is suspended.** `RunRoutineNow` honours
     * `STATE_SUSPENDED` and would refuse, so offering a button guaranteed to fail is worse than an
     * honest no. ⚠ Also the path a picked candidate takes (CL-3), so the state is the one read at the
     * pick, not the one read when the question was asked.
     */
    private fun routineCard(sessionContext: SessionContext, row: RoutineRow, explanation: String): MiaAnswer {
        val (routineId, name, suspended, enabled) = row
        if (suspended) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "\u201C$name\u201D is suspended \u2014 the engine stopped it after it " +
                    "misbehaved. You can look at it in Home's Automations tab.",
            )
        }
        val token = newToken()
        actions.put(token = token, action = PendingMiaAction.Routine(routineId, name))
        return answer(
            sessionContext = sessionContext,
            verdict = MiaAnswer.VERDICT_CONFIRM,
            explanation = explanation,
            action = MiaAction.create(
                context = sessionContext.context,
                token = token,
                // ⚠ The RESOLVED routine's own name, never the fragment typed.
                title = "Run $name",
                detail = if (enabled) "Runs now on this device" else "Currently off \u2014 runs now anyway",
            ),
        )
    }

    /** `(routineId, name, suspended, enabled)` for every routine in the realm. */
    private fun routines(sessionContext: SessionContext): List<RoutineRow> =
        (sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = sessionContext.context,
                    type = TList.ID,
                    relationId = RoutineService.Relations.ROUTINES,
                ),
                isEntity = false,
                elementSchemaId = Routine.ID,
            )
        ) ?: emptySequence()).mapNotNull { data ->
            val routine = data as? Routine ?: return@mapNotNull null
            runCatching {
                RoutineRow(
                    routineId = routine.routineId.get(),
                    name = routine.name.get(),
                    suspended = routine.state.get() == Routine.STATE_SUSPENDED,
                    enabled = routine.enabled.get(),
                )
            }.getOrNull()
        }.toList()

    private data class RoutineRow(
        val routineId: String,
        val name: String,
        val suspended: Boolean,
        val enabled: Boolean,
    )

    /** `2026-07-16T13:00` → `2026-07-16 13:00`; deliberately unlocalised for now. */
    private fun clock(at: LocalDateTime): String =
        "${at.hour.toString().padStart(2, '0')}:${at.minute.toString().padStart(2, '0')}"

    private fun describe(value: LocalDateTime): String =
        "${value.date} ${value.hour.toString().padStart(2, '0')}:" +
            value.minute.toString().padStart(2, '0')

    /**
     * Turns a resolved device search into something to tap — or into an honest refusal.
     *
     * ⚠⚠ **Never guesses between candidates.** Two lamps matching "lamp" is exactly where a
     * keyword router would pick one and be confidently wrong, and the cost here is physical.
     * MQ-D4's disambiguation rule with actuation behind it.
     */
    private fun confirmation(
        sessionContext: SessionContext,
        plan: QueryPlan.ControlDevice,
        hits: List<MiaHit>,
    ): MiaAnswer = when (hits.size) {
        0 -> answer(
            sessionContext,
            MiaAnswer.VERDICT_NO_MATCH,
            "I couldn't find a device called “${plan.text}”.",
        )

        1 -> {
            val hit = hits.single()
            // ⚠ The key out of the row's own id. `IssueDeviceCommand` takes a bare `deviceId`, so
            // the citation's `DataId` is unwrapped exactly here and nowhere else — the id stays
            // the address everywhere above this line.
            deviceCard(sessionContext, hit.deviceKey(), hit.title.get(), hit.subtitle.get(), plan.on, plan.explanation, plan.level)
        }

        // ⭐ §25, CL-3: several devices match, so ask which, with one chip per candidate.
        // ⚠⚠ Exactly where a keyword router would pick one and be confidently wrong, and here the
        // cost is physical. A label carries the room when two names collide ("Lamp (Bedroom)").
        else -> {
            val collides = hits.groupBy { it.title.get() }.filterValues { it.size > 1 }.keys
            clarification(
                sessionContext,
                QueryPlan.Clarify(
                    op = IssueDeviceCommand.ID,
                    // ⚠ The on/off (or the level) the user said, carried so the pick does not re-read
                    // the utterance.
                    heard = mapOf(IssueDeviceCommand.Params.ARG_VALUE to (plan.level ?: plan.on)),
                    param = IssueDeviceCommand.Params.TARGET_DEVICE_ID,
                    reason = ClarifyReason.AMBIGUOUS,
                    choices = hits.map { hit ->
                        val title = hit.title.get()
                        val label = if (title in collides && hit.subtitle.get().isNotEmpty()) "$title (${hit.subtitle.get()})" else title
                        Choice(label = label, reply = CANDIDATE_PREFIX + hit.deviceKey())
                    },
                    explanation = "Which “${plan.text}” did you mean?",
                ),
            )
        }
    }

    /** The card for one resolved device: what will happen, and the token that makes it happen. */
    private fun deviceCard(
        sessionContext: SessionContext,
        deviceId: String,
        name: String,
        detail: String,
        on: Boolean,
        explanation: String,
        level: Int? = null,
    ): MiaAnswer {
        val token = newToken()
        actions.put(token = token, action = PendingMiaAction.Device(deviceId = deviceId, deviceName = name, on = on, level = level))
        return answer(
            sessionContext = sessionContext,
            verdict = MiaAnswer.VERDICT_CONFIRM,
            explanation = explanation,
            action = MiaAction.create(
                context = sessionContext.context,
                token = token,
                // ⚠ The RESOLVED device's own name, not the fragment the user typed — the point of
                // the cell is to show what will actually happen.
                title = when {
                    level != null -> "Set $name to $level%"
                    on -> "Turn on $name"
                    else -> "Turn off $name"
                },
                detail = detail,
            ),
        )
    }

    /**
     * The card for the candidate a reply picked (`mia-query-layer.md` §25, CL-3).
     *
     * ⚠⚠ The grant is checked again here: a source revoked between the question and the pick is
     * refused, never acted on from a decision made minutes earlier. And a routine is re-read by
     * id, so one deleted or suspended meanwhile is refused rather than offered.
     */
    internal fun confirmCandidate(
        sessionContext: SessionContext,
        clarify: QueryPlan.Clarify,
        choice: Choice,
        granted: Set<MiaSource>,
    ): MiaAnswer {
        val id = choice.reply.removePrefix(CANDIDATE_PREFIX)
        val source = clarify.source
        if (source !in granted) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I'm not allowed to use that any more. You can turn it back on in Mia's settings.",
            )
        }
        return when (clarify.op) {
            IssueDeviceCommand.ID -> {
                // A Boolean is on/off; an Int is a level (see the clarification above).
                val heard = clarify.heard[IssueDeviceCommand.Params.ARG_VALUE]
                deviceCard(
                    sessionContext,
                    deviceId = id,
                    name = choice.label,
                    detail = "",
                    on = (heard as? Boolean) ?: ((heard as? Int ?: 0) > 0),
                    explanation = clarify.explanation,
                    level = heard as? Int,
                )
            }
            RunRoutineNow.ID -> routines(sessionContext).firstOrNull { it.routineId == id }
                ?.let { routineCard(sessionContext, it, clarify.explanation) }
                ?: answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, "That routine isn't there any more.")
            else -> answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, "That question is no longer open. Ask me again.")
        }
    }

    /**
     * ⚠ An unknown zone resolves to UTC rather than failing the turn: a wrong-by-hours
     * window is a visibly odd answer the user can correct, where a failed turn tells them
     * nothing at all. The resolved range is quoted back in the explanation either way.
     */
    private fun zoneOf(id: String): TimeZone =
        runCatching { TimeZone.of(id) }.getOrElse { TimeZone.UTC }

    /**
     * Every lowering returns a list; only the element type differs. Mapping them all to one
     * [MiaHit] here is what keeps the *answer* shape independent of which plan ran — and
     * what makes a new source cost a `when` branch rather than a wire change.
     *
     * ⚠ Each branch reads the row's **own** identifier into [MiaHit.reference] — a path, a
     * `placeId`, a `momentId` — because that is what a tap-through has to resolve in the
     * owning app. Mia never mints an id of its own.
     */

    /**
     * A row's identity in its OWNING service's vocabulary (`control-cross-app-open.md` CO-D1).
     *
     * ⚠⚠ **The type must be the owning schema's own id**, never one Mia invents: it is what Control
     * routes on, and what the chat cell picks a glyph from. A near-miss here produces a citation
     * that renders perfectly and opens nothing.
     */
    private fun rowId(sessionContext: SessionContext, type: String, key: String): DataId =
        DataId.StringDataId.create(
            context = sessionContext.context,
            type = type,
            keyValue = key,
        )

    /**
     * A stable string for de-duplicating hits across several chains (the place-join's stage two).
     *
     * ⚠ Type **and** key. Two services may legitimately key rows the same way — a `placeId` and a
     * `momentId` are both opaque strings — and folding them together would silently drop a real
     * result whenever the two happened to collide.
     */
    private fun MiaHit.dedupeKey(): String {
        val id = target
        val key = (id as? DataId.StringDataId)?.keyValue?.get() ?: id.toString()
        return id.type.get() + "|" + key
    }

    /** ⚠ Empty when the citation is not a simple keyed row, which no device hit ever is. */
    private fun MiaHit.deviceKey(): String =
        (target as? DataId.StringDataId)?.keyValue?.get().orEmpty()

    /**
     * The citations for a label or visual-search answer, **with every path that no longer names a
     * live photograph dropped** (P0g, `mia-query-layer.md` §18) — or `null` when that could not be
     * checked.
     *
     * ⚠⚠ **A filter on the read, never a delete.** A `MediaLabel` outlives its file today (nothing
     * removes it on delete), and a trashed photo has *moved* to `/Trash/…`, so both leave a row whose
     * path has no `File`. Dropping the hit here and keeping the row is what lets a restore bring the
     * citation back with no re-index — and what keeps Mia read-only (MQ-D10). Deleting the rows is
     * P0f-b / P10's, elsewhere.
     *
     * ⚠⚠ **A stale row must not cost a live one its place.** The chain's `take` counted rows, so a
     * deleted photo ranked above a live one used to fill a slot that is now empty — the same cost the
     * `__indexed` marker always had (§14.3). So when the verified answer comes back short of [limit]
     * *and* the chain was full (more rows may exist), the chain re-runs with a wider `take` —
     * ×[WIDEN_FACTOR], capped at [QueryPlanLowering.MAX_ROWS] — and the first [limit] live hits are
     * kept. A ranked `photosLike` keeps its order: a wider top-k starts with the narrower one.
     *
     * ⚠⚠ **Any failed read is `null`, which the caller answers as UNAVAILABLE** — the existence
     * read, a refused chain or a widening round alike. Citing unverified paths would put back the
     * dead targets this exists to remove, and an empty ANSWERED renders as "nothing matched"
     * (§14.1). Returning the partial set on a failed widening round was rejected for the same reason
     * the main path does not: a short list served in the confident voice of a complete one.
     */
    private suspend fun liveCitations(
        sessionContext: SessionContext,
        plan: QueryPlan,
        granted: Set<MiaSource>,
        firstRows: Data?,
    ): List<MiaHit>? {
        val lowering = QueryPlanLowering(sessionContext.context)
        val (limit, widen) = when (plan) {
            is QueryPlan.FindPhotosOfLabel -> plan.limit to { take: Int -> lowering.lowerLabelSearch(plan.text, take) }
            is QueryPlan.FindPhotosLike -> plan.limit to { take: Int -> lowering.lowerPhotosLike(plan.text, take) }
            is QueryPlan.FindFilesContaining -> plan.limit to { take: Int -> lowering.lowerFilesContaining(plan.text, take) }
            else -> error("not a cited-path plan: ${plan::class.simpleName}")
        }
        val executor = LocalTaskExecutor(sessionContext)
        val policy = QueryPlanLowering.policyFor(granted)
        // ⚠ Across rounds, so a wider round only asks about paths it has not already settled.
        val live = mutableMapOf<String, Boolean>()

        var requested = limit
        var rows = (firstRows as? TList<*>)?.toList().orEmpty()
        while (true) {
            val unsettled = rows.mapNotNull(::citedPath).distinct().filterNot { it in live }
            val found = livePaths(sessionContext, lowering, executor, unsettled) ?: return null
            unsettled.forEach { live[it] = it in found }

            val hits = hitsOf(sessionContext, rows.filter { row -> citedPath(row)?.let { live[it] } != false })
            val exhausted = rows.size < requested
            if (hits.size >= limit || exhausted || requested >= QueryPlanLowering.MAX_ROWS) {
                return hits.take(limit)
            }

            requested = minOf(requested * WIDEN_FACTOR, QueryPlanLowering.MAX_ROWS)
            val callstack = widen(requested)
            if (MiaChainValidator.validate(callstack, policy) !is MiaChainValidator.Verdict.Allowed) {
                println("Mia: widened ${plan::class.simpleName} chain refused at take=$requested")
                return null
            }
            val result = executor.executeAsync(sessionContext.context.dataFactory().createList<Data>(callstack))
            if (result !is TResult.Success<*>) {
                println("Mia: widened ${plan::class.simpleName} chain failed — ${(result as? TResult.Failure<*>)?.error}")
                return null
            }
            rows = (result.value as? TList<*>)?.toList().orEmpty()
        }
    }

    /**
     * **"How much did I pay for X"** (`core-chain-aggregates.md` A4, §4.4) over the documents the
     * search found.
     *
     * ⚠⚠ **Never a `0` for "nothing to add".** Each way the answer can be short is said in it:
     * no document, no amount, amounts in an unknown currency, the search's 100-document cap, and a
     * mention read that filled its bound — which is refused outright, never summed.
     *
     * ⚠⚠ **The sum is over the rows this answer cites**, not a separate `sumOf` chain: every line
     * added must be shown, so the rows are read anyway, and a second read with its own bound could
     * add up a different set than the one on screen.
     *
     * ⚠ **One document, one count.** The same bytes uploaded twice are two contents with one
     * `File.ContentHash`; only the best-ranked of them is read.
     */
    private suspend fun sumPaid(
        sessionContext: SessionContext,
        plan: QueryPlan.SumPaid,
        granted: Set<MiaSource>,
        matchRows: Data?,
        zone: TimeZone,
    ): MiaAnswer {
        // ⚠⚠ The mention reads' own policy names the inference service, which three grants share:
        // it cannot tell DOCUMENT_TEXT apart. So the grant is checked HERE, not left to the fact
        // that stage one would have been refused (MQ-D10's defence in depth).
        if (MiaSource.DOCUMENT_TEXT !in granted) {
            return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)
        }
        val text = plan.text
        val matches = (matchRows as? TList<*>)?.toList().orEmpty().filterIsInstance<FileTextMatch>()
        val nothing = "None of your documents mention \u201C$text\u201D, so there is nothing to add up."
        if (matches.isEmpty()) return answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, nothing)
        val searchCapped = matches.size >= FilesContaining.MAX_RESULTS

        val lowering = QueryPlanLowering(sessionContext.context)
        val executor = LocalTaskExecutor(sessionContext)
        val hashes = liveFileHashes(sessionContext, lowering, executor, matches.map { it.filePath.get() }.distinct())
            ?: return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)

        // One content per hash, in the search's order; each content cited at its best-ranked path.
        val byKey = LinkedHashMap<String, Pair<String, String>>()
        var duplicates = 0
        for (match in matches) {
            val path = match.filePath.get()
            if (path !in hashes) continue
            val contentId = match.contentId.get()
            val key = hashes[path]?.let { "hash:$it" } ?: "content:$contentId"
            val existing = byKey[key]
            if (existing == null) byKey[key] = contentId to path else if (existing.first != contentId) duplicates++
        }
        if (byKey.isEmpty()) return answer(sessionContext, MiaAnswer.VERDICT_NO_MATCH, nothing)
        val pathOf = byKey.values.associate { it }
        val allContentIds = byKey.values.map { it.first }.distinct()

        // §4.6: a span keeps the documents DATED inside it, by the date each one states. ⚠ An undated
        // document is left out and counted, never placed by its upload — an imported folder of years
        // of receipts would all fall on one day.
        var undated = 0
        val contentIds = plan.window?.let { window ->
            val days = readFacts(sessionContext, executor, lowering.lowerDocumentFacts(allContentIds, QueryPlanLowering.MENTIONS_LIMIT))
                ?: return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)
            val first = Instant.fromEpochMilliseconds(window.startMs).toLocalDateTime(zone).date.toEpochDays()
            val last = Instant.fromEpochMilliseconds(window.endMsExclusive - 1).toLocalDateTime(zone).date.toEpochDays()
            undated = allContentIds.count { days[it] == null }
            allContentIds.filter { id -> days[id]?.let { it in first..last } == true }
        } ?: allContentIds
        val undatedNote = if (undated > 0) {
            " ${count(undated, "document")} that ${if (undated == 1) "mentions" else "mention"} it " +
                "${if (undated == 1) "has" else "have"} no date I could read, so ${if (undated == 1) "it is" else "they are"} left out."
        } else ""
        if (contentIds.isEmpty()) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "None of the documents that mention \u201C$text\u201D is dated ${plan.window?.label}.$undatedNote",
            )
        }

        var fromTotals = false
        var read = readMentions(sessionContext, executor, lowering.lowerMentionsOnLines(contentIds, text, QueryPlanLowering.MENTIONS_LIMIT))
            ?: return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)
        // ⚠⚠ The saturation check is on what the READ returned, before any narrowing below: a full
        // read may have stopped short, and a total over it would look complete and be low.
        var saturated = read.size >= QueryPlanLowering.MENTIONS_LIMIT
        var rows = read.filter { namesTheThing(it.line.get(), text) }
        if (rows.isEmpty() && !saturated) {
            fromTotals = true
            read = readMentions(sessionContext, executor, lowering.lowerTotalMentions(contentIds, QueryPlanLowering.MENTIONS_LIMIT))
                ?: return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)
            saturated = read.size >= QueryPlanLowering.MENTIONS_LIMIT
            // ⚠⚠ ONE total per document, the last on it: a receipt prints "Summe" and then "Zu
            // zahlen", an invoice "Total" and then "Amount due" — the same money twice.
            rows = read.groupBy { it.contentId.get() }.values.map { perDocument -> perDocument.maxBy { it.position.get() } }
        }
        if (saturated) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_UNAVAILABLE,
                "\u201C$text\u201D matches more amounts than I can add up in one go, so I won't give you a total that may be short.",
            )
        }
        val documents = contentIds.size
        if (rows.isEmpty()) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I found ${count(documents, "document")} that ${if (documents == 1) "mentions" else "mention"} " +
                    "\u201C$text\u201D, but no amount on ${if (documents == 1) "it" else "them"} I could read.",
            )
        }

        // ⚠ One identical line per document: a ticket prints its fare line on two pages, and
        // the same line twice is the same money once (measured, §4.5).
        val beforeLineDedupe = rows.size
        rows = rows.distinctBy { listOf(it.contentId.get(), it.line.get(), it.amount.minor.get(), currencyOf(it)) }
        // ⚠ Said, because a receipt that really bought the same thing twice on two identical lines is
        // indistinguishable from a page printed twice.
        val linesCollapsed = rows.size < beforeLineDedupe
        val docsFound = rows.map { it.contentId.get() }.distinct().size
        // ⚠⚠ Nothing is paid by an offer or an estimate: its amounts are named, never added.
        val quotes = rows.filter { AmountMention.Roles.kindOf(roleOf(it)) == AmountMention.Roles.QUOTE }
        // ⚠⚠ A final invoice's total is the whole price, and the installments invoiced before it are
        // inside it — adding both is not a risk, it is wrong (measured: twice the real figure). So
        // with a final invoice among the matches, installment invoices are named, not added.
        // ⚠ Only when they fit inside it: an installment of ANOTHER job that also matches the words
        // would not, and dropping it would be a wrong total said confidently.
        val finals = rows.filter { AmountMention.Roles.kindOf(roleOf(it)) == AmountMention.Roles.FINAL }
        val installmentRows = rows.filter { AmountMention.Roles.kindOf(roleOf(it)) == AmountMention.Roles.INSTALLMENT }
        val installments = if (finals.isNotEmpty() && fitsWithin(installmentRows, finals)) installmentRows else emptyList()
        val unexplainedInstallments = finals.isNotEmpty() && installmentRows.isNotEmpty() && installments.isEmpty()
        val counted = rows.filterNot { it in quotes || it in installments }
        val quoteNote = quotes.takeIf { it.isNotEmpty() }?.let { rowsOfQuotes ->
            val n = rowsOfQuotes.map { it.contentId.get() }.distinct().size
            "${count(n, "offer or estimate")} (${rowsOfQuotes.joinToString(", ") { money(it.amount.minor.get(), currencyOf(it)) }})"
        }
        val installmentNote = installments.takeIf { it.isNotEmpty() }?.let { left ->
            val n = left.map { it.contentId.get() }.distinct().size
            "${count(n, "installment invoice")} (${left.joinToString(", ") { money(it.amount.minor.get(), currencyOf(it)) }}), " +
                "which the final invoice's total covers"
        }
        if (counted.isEmpty()) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I only found $quoteNote for \u201C$text\u201D \u2014 nothing that says it was paid.",
                hitsFor(sessionContext, rows, pathOf),
            )
        }

        val totals = LinkedHashMap<String, Long>()
        val unknown = ArrayList<Long>()
        for (row in counted) {
            val minor = row.amount.minor.get()
            val currency = runCatching { row.amount.currency?.get() }.getOrNull()?.takeIf { CurrencyCode.isWellFormed(it) }
            if (currency == null) {
                unknown += minor
                continue
            }
            val sum = addExactly(totals[currency] ?: 0L, minor)
                ?: return answer(sessionContext, MiaAnswer.VERDICT_UNAVAILABLE, UNAVAILABLE_TEXT)
            totals[currency] = sum
        }

        val sentence = StringBuilder()
        val docsCited = counted.map { it.contentId.get() }.distinct().size
        // ⚠ Documents that mention it but had no amount line naming it — said, never silently
        // dropped from a total that would then look complete.
        val uncounted = documents - docsFound
        if (totals.isEmpty()) {
            sentence.append(
                "I found ${count(unknown.size, "amount")} for \u201C$text\u201D (${unknown.joinToString(", ") { money(it, null) }}), " +
                    "but not which currency ${if (unknown.size == 1) "it is" else "they are"} in, so I can't give a total.",
            )
        } else {
            val sums = totals.entries.joinToString(" and ") { (currency, minor) ->
                if (minor < 0) "a net refund of ${money(-minor, currency)}" else money(minor, currency)
            }
            if (fromTotals) {
                sentence.append(
                    "No line names \u201C$text\u201D, so these are the totals of the ${count(docsCited, "document")} " +
                        "that mention it: $sums.",
                )
            } else {
                sentence.append("You paid $sums for \u201C$text\u201D, across ${count(counted.size - unknown.size, "line")} in ${count(docsCited, "document")}.")
            }
            if (unknown.isNotEmpty()) {
                sentence.append(
                    " Not counted: ${count(unknown.size, "amount")} whose currency I couldn't tell (" +
                        unknown.joinToString(", ") { money(it, null) } + ").",
                )
            }
        }
        if (!fromTotals && uncounted > 0) {
            sentence.append(
                " ${count(uncounted, "other document")} ${if (uncounted == 1) "mentions" else "mention"} it, " +
                    "but no line with an amount on ${if (uncounted == 1) "it names" else "them names"} it.",
            )
        }
        quoteNote?.let { sentence.append(" Left out: $it \u2014 nothing is paid by an offer.") }
        installmentNote?.let { sentence.append(" Left out: $it.") }
        overlapsIn(counted, fromTotals, unexplainedInstallments)?.let { sentence.append(" \u26A0 These may overlap: $it.") }
        if (linesCollapsed) sentence.append(" An identical line within one document is counted once.")
        if (duplicates > 0) sentence.append(" A document saved more than once is counted once.")
        plan.window?.let { sentence.append(" Counted by the date each document states (${it.label}).") }
        sentence.append(undatedNote)
        if (searchCapped) {
            sentence.append(
                " The search stops at its ${FilesContaining.MAX_RESULTS} best matches, so the real total may be higher.",
            )
        }

        return answer(sessionContext, MiaAnswer.VERDICT_ANSWERED, sentence.toString(), hitsFor(sessionContext, rows, pathOf))
    }

    /**
     * What may make a sum count one payment twice — **said, never silently resolved** (§4.5). Rules
     * cannot tell from text alone that a final invoice contains its installments or that a receipt
     * repeats its invoice, so the answer adds what it found and names the risk.
     */
    private fun overlapsIn(counted: List<AmountMention>, fromTotals: Boolean, unexplainedInstallments: Boolean): String? {
        val documents = counted.groupBy { it.contentId.get() }
        val kinds = documents.values.mapNotNull { rows -> rows.firstNotNullOfOrNull { AmountMention.Roles.kindOf(roleOf(it)) } }.toSet()
        val risks = ArrayList<String>()
        if (unexplainedInstallments) {
            risks += "installment invoices beside a final invoice that does not cover them"
        }
        if (AmountMention.Roles.ORDER in kinds && documents.size > 1) {
            risks += "an order confirmation, which an invoice or a receipt may repeat"
        }
        // ⚠ Totals only, and only a few documents: a line item repeats across receipts by nature
        // ("Versand 4,95"), and twelve monthly invoices of one amount are a subscription, not a duplicate.
        if (fromTotals) counted.groupBy { currencyOf(it) to it.amount.minor.get() }
            .filter { (_, rows) -> rows.map { it.contentId.get() }.distinct().size in 2..3 }
            .forEach { (key, rows) ->
                val n = rows.map { it.contentId.get() }.distinct().size
                risks += "the same amount (${money(key.second, key.first)}) in $n documents, which may be one payment"
            }
        return risks.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /** Whether, per currency, [installments] add up to no more than [finals]. */
    private fun fitsWithin(installments: List<AmountMention>, finals: List<AmountMention>): Boolean {
        val finalSums = finals.groupBy { currencyOf(it) }.mapValues { (_, rows) -> rows.sumOf { it.amount.minor.get() } }
        return installments.groupBy { currencyOf(it) }.all { (currency, rows) ->
            rows.sumOf { it.amount.minor.get() } <= (finalSums[currency] ?: return@all false)
        }
    }

    private fun hitsFor(sessionContext: SessionContext, rows: List<AmountMention>, pathOf: Map<String, String>): List<MiaHit> =
        rows.map { row ->
            val path = pathOf[row.contentId.get()] ?: ""
            MiaHit.create(
                context = sessionContext.context,
                target = rowId(sessionContext, File.ID, path),
                title = path.substringAfterLast('/'),
                subtitle = row.line.get(),
                atMs = MiaHit.UNKNOWN_AT_MS,
            )
        }

    private fun roleOf(row: AmountMention): String? = runCatching { row.role?.get() }.getOrNull()

    private fun currencyOf(row: AmountMention): String? =
        runCatching { row.amount.currency?.get() }.getOrNull()?.takeIf { CurrencyCode.isWellFormed(it) }

    /** `path → contentHash` (`null` when unhashed) for each of [paths] that is a live, untrashed file. */
    private suspend fun liveFileHashes(
        sessionContext: SessionContext,
        lowering: QueryPlanLowering,
        executor: LocalTaskExecutor,
        paths: List<String>,
    ): Map<String, String?>? {
        val found = HashMap<String, String?>()
        for (chunk in paths.filterNot(::isTrashedPath).chunked(QueryPlanLowering.EXISTENCE_CHUNK)) {
            val callstack = lowering.lowerLiveFilesWithHashes(chunk)
            val verdict = MiaChainValidator.validate(callstack, QueryPlanLowering.CONTENT_HASH_POLICY)
            if (verdict is MiaChainValidator.Verdict.Refused) {
                println("Mia: content-hash read refused by the validator — ${verdict.reason}")
                return null
            }
            val result = executor.executeAsync(sessionContext.context.dataFactory().createList<Data>(callstack))
            if (result !is TResult.Success<*>) {
                println("Mia: content-hash read failed — ${(result as? TResult.Failure<*>)?.error}")
                return null
            }
            (result.value as? TList<*>)?.toList().orEmpty().forEach { row ->
                val entity = row as? Entity<*> ?: return@forEach
                val path = runCatching { entity.optionalFieldValue<TString>(File.Field.PATH)?.get() }.getOrNull() ?: return@forEach
                if (path !in chunk) return@forEach
                found[path] = runCatching { entity.get(File.ContentHash)?.get() }.getOrNull()?.takeIf { it.isNotEmpty() }
            }
        }
        return found
    }

    /** `contentId → epochDay` (absent when undated) of one validated facts read, or `null` on failure. */
    private suspend fun readFacts(
        sessionContext: SessionContext,
        executor: LocalTaskExecutor,
        callstack: List<Data>,
    ): Map<String, Long?>? {
        val verdict = MiaChainValidator.validate(callstack, QueryPlanLowering.MENTIONS_POLICY)
        if (verdict is MiaChainValidator.Verdict.Refused) {
            println("Mia: document facts read refused by the validator — ${verdict.reason}")
            return null
        }
        val result = executor.executeAsync(sessionContext.context.dataFactory().createList<Data>(callstack))
        if (result !is TResult.Success<*>) {
            println("Mia: document facts read failed — ${(result as? TResult.Failure<*>)?.error}")
            return null
        }
        return (result.value as? TList<*>)?.toList().orEmpty().filterIsInstance<DocumentFacts>()
            .associate { it.contentId.get() to runCatching { it.epochDay?.get() }.getOrNull() }
    }

    /** One validated mention read, or `null` when it was refused or failed. */
    private suspend fun readMentions(
        sessionContext: SessionContext,
        executor: LocalTaskExecutor,
        callstack: List<Data>,
    ): List<AmountMention>? {
        val verdict = MiaChainValidator.validate(callstack, QueryPlanLowering.MENTIONS_POLICY)
        if (verdict is MiaChainValidator.Verdict.Refused) {
            println("Mia: mention read refused by the validator — ${verdict.reason}")
            return null
        }
        val result = executor.executeAsync(sessionContext.context.dataFactory().createList<Data>(callstack))
        if (result !is TResult.Success<*>) {
            println("Mia: mention read failed — ${(result as? TResult.Failure<*>)?.error}")
            return null
        }
        return (result.value as? TList<*>)?.toList().orEmpty().filterIsInstance<AmountMention>()
    }

    /**
     * Whether [line] names [thing] as a word, not inside another one: "tea" is not in "steak", "rent"
     * is not in "parent". ⚠ A word of five letters or more may END a longer one, because German
     * builds compounds that way — "Erdbeermarmelade" is marmalade — and a short one may not.
     */
    private fun namesTheThing(line: String, thing: String): Boolean {
        val pattern = Regex.escape(thing.trim())
        val start = if (thing.trim().length >= 5) "" else "(?<![\\p{L}\\p{N}])"
        return Regex("$start$pattern(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE).containsMatchIn(line)
    }

    private fun addExactly(a: Long, b: Long): Long? {
        val sum = a + b
        return if ((a xor sum) and (b xor sum) < 0) null else sum
    }

    private fun count(n: Int, noun: String): String = if (n == 1) "1 $noun" else "$n ${noun}s"

    /** `EUR 5.59`, or `4.00` with no currency. ⚠ A plain form: the answer is the same text everywhere. */
    private fun money(minor: Long, currency: String?): String {
        val sign = if (minor < 0) "-" else ""
        val abs = if (minor == Long.MIN_VALUE) Long.MAX_VALUE else kotlin.math.abs(minor)
        val amount = "$sign${abs / 100}.${(abs % 100).toString().padStart(2, '0')}"
        return if (currency == null) amount else "$currency $amount"
    }

    /** The path a derived row cites, or `null` for a row that is not one (the marker included). */
    private fun citedPath(row: Any?): String? = when (row) {
        is MediaLabel if row.label.get() == INDEX_MARKER_LABEL -> null
        is MediaLabel -> row.filePath.get()
        is SimilarPhoto -> row.filePath.get()
        is FileTextMatch -> row.filePath.get()
        else -> null
    }

    /**
     * Which of [paths] name a live, untrashed `File` row — `null` when the file plane could not say.
     *
     * ⚠ A trashed path is settled without a read: `/Trash/…` *has* a `File` row, but a photo in the
     * trash is not one to cite. ⚠ One chain per [QueryPlanLowering.EXISTENCE_CHUNK] paths, never one
     * per hit, and each reply is bounded by its chunk rather than by the realm.
     */
    /** Whether any device at all matches [text] by name: one bounded, validated read. */
    private suspend fun anyDeviceNamed(sessionContext: SessionContext, text: String, granted: Set<MiaSource>): Boolean {
        val callstack = QueryPlanLowering(sessionContext.context).lowerDeviceSearch(text, limit = 1)
        if (MiaChainValidator.validate(callstack, QueryPlanLowering.policyFor(granted)) is MiaChainValidator.Verdict.Refused) return false
        val result = LocalTaskExecutor(sessionContext).executeAsync(sessionContext.context.dataFactory().createList<Data>(callstack))
        return ((result as? TResult.Success<*>)?.value as? TList<*>)?.toList().orEmpty().isNotEmpty()
    }

    private suspend fun livePaths(
        sessionContext: SessionContext,
        lowering: QueryPlanLowering,
        executor: LocalTaskExecutor,
        paths: List<String>,
    ): Set<String>? {
        val found = mutableSetOf<String>()
        for (chunk in paths.filterNot(::isTrashedPath).chunked(QueryPlanLowering.EXISTENCE_CHUNK)) {
            val callstack = lowering.lowerLiveFiles(chunk)
            val verdict = MiaChainValidator.validate(callstack, QueryPlanLowering.EXISTENCE_POLICY)
            if (verdict is MiaChainValidator.Verdict.Refused) {
                // ⚠ A bug on our side, like the main path's refusal — never the user's.
                println("Mia: existence read refused by the validator — ${verdict.reason}")
                return null
            }
            val result = executor.executeAsync(sessionContext.context.dataFactory().createList<Data>(callstack))
            if (result !is TResult.Success<*>) {
                println("Mia: existence read failed — ${(result as? TResult.Failure<*>)?.error}")
                return null
            }
            (result.value as? TList<*>)?.toList().orEmpty().forEach { row ->
                val path = (row as? Entity<*>)
                    ?.let { runCatching { it.optionalFieldValue<TString>(File.Field.PATH)?.get() }.getOrNull() }
                if (path != null && path in chunk) found += path
            }
        }
        return found
    }

    private fun hitsOf(sessionContext: SessionContext, value: Data?): List<MiaHit> =
        hitsOf(sessionContext, (value as? TList<*>)?.toList().orEmpty())

    private fun hitsOf(sessionContext: SessionContext, rows: List<Any?>): List<MiaHit> {
        val context = sessionContext.context
        return rows.mapNotNull { row ->
            when (row) {
                is CapturedPhoto -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, File.ID, row.path.get()),
                    title = row.path.get().substringAfterLast('/'),
                    subtitle = row.path.get().substringBeforeLast('/', "/"),
                    atMs = row.capturedAt.get(),
                )

                // ⚠⚠ IN-3a's `__indexed` marker is MACHINERY and must never be citable. Found by a
                // test: "photos of indexed" matched it, because the search is a `contains` and the
                // sentinel contains that word. ⚠ Dropped here rather than in the chain because
                // excluding it there needs a `notEqualTo` predicate the DSL does not have — so a
                // file whose only row is the marker still consumes one slot of the chain's `take`,
                // which is a mild ranking cost recorded rather than hidden (§14.3).
                is MediaLabel if row.label.get() == INDEX_MARKER_LABEL -> null

                // ⚠⚠ A label row is cited as the FILE it is about, never as itself: the user asked
                // about photographs, and a "MediaLabel" in the results would be showing our working.
                // ⚠ `atMs = 0` is MiaHit's documented "unknown", not 1970 — the label row carries no
                // capture time and re-reading the file for one field is not worth a second chain.
                is MediaLabel -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, File.ID, row.filePath.get()),
                    title = row.filePath.get().substringAfterLast('/'),
                    subtitle = row.label.get(),
                    atMs = 0,
                )

                // MQ-4. ⚠ The score is deliberately NOT shown. "82% similar" reads as a measured
                // confidence, and it is a raw cosine against one model's space — a number whose
                // scale is meaningless to a user (`models.md` §3.7.2: nothing in a real library
                // even reaches p = 0.5). Ranking is what the score is for; the ORDER carries it.
                is SimilarPhoto -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, File.ID, row.filePath.get()),
                    title = row.filePath.get().substringAfterLast('/'),
                    subtitle = row.filePath.get().substringBeforeLast('/', "/"),
                    // ⚠ MiaHit's documented "unknown", as for a label row: the op returns a path
                    // and a score, and re-reading each file for its capture time is a second chain
                    // per result.
                    atMs = 0,
                )

                // CS-D9. ⚠ The passage is the subline: it is why this file answered, and the only
                // thing that tells a text hit from a name hit. ⚠ The score is not shown, for
                // `SimilarPhoto`'s reason — `scorePerMille` is a rank within one answer (§10.3),
                // and the ORDER carries it. `atMs` is MiaHit's documented "unknown".
                is FileTextMatch -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, File.ID, row.filePath.get()),
                    title = row.filePath.get().substringAfterLast('/'),
                    subtitle = row.snippet.get(),
                    atMs = MiaHit.UNKNOWN_AT_MS,
                )

                is Place -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, Place.ID, row.placeId.get()),
                    title = row.label.get(),
                    subtitle = row.city.get(),
                    atMs = row.capturedAt.get(),
                )

                is Moment -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, Moment.ID, row.momentId.get()),
                    title = row.title.get(),
                    // The moment's own category ("Visit", "Activity", "Movement") is the
                    // most useful second line, and it is already a plain string.
                    subtitle = row.kind.get(),
                    atMs = row.timestamp.get(),
                )

                is Workout -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, Workout.ID, row.workoutId.get()),
                    title = row.title.get().ifEmpty { row.activityType.get() },
                    subtitle = row.activityType.get(),
                    atMs = row.start.get(),
                )

                is HomeDevice -> MiaHit.create(
                    context = context,
                    target = rowId(sessionContext, HomeDevice.ID, row.deviceId.get()),
                    title = row.name.get(),
                    subtitle = row.room.get(),
                )

                // ⚠ Must stay LAST: `Folder` is a `File`, and a projected file row arrives
                // as a generic `Entity`, so an earlier branch would swallow the typed rows
                // above.
                is Entity<*> -> {
                    val path = runCatching { row.optionalFieldValue<TString>(File.Field.PATH)?.get() }
                        .getOrNull()
                        ?: return@mapNotNull null
                    MiaHit.create(
                        context = context,
                        target = rowId(sessionContext, File.ID, path),
                        title = path.substringAfterLast('/'),
                        subtitle = path.substringBeforeLast('/', "/"),
                        atMs = row.get(File.CreatedAt)?.get() ?: MiaHit.UNKNOWN_AT_MS,
                    )
                }

                else -> null
            }
        }
    }

    /**
     * Asks for one param of a command (`mia-query-layer.md` §25, CL-D4).
     *
     * ⚠⚠ **The write's preconditions are checked BEFORE asking**, for the rule
     * [eventConfirmation] follows: asking "what time?" for an event the calendar will refuse
     * (no write grant, no default calendar) walks the user through a request that then fails.
     * The refusal is the same sentence the confirmation would have given.
     */
    private fun clarification(sessionContext: SessionContext, plan: QueryPlan.Clarify): MiaAnswer {
        if (plan.source == MiaSource.CALENDAR) {
            calendarRefusal(sessionContext)?.let { return it }
        }
        val token = newToken()
        actions.putClarification(token, plan)
        val context = sessionContext.context
        return answer(
            sessionContext = sessionContext,
            verdict = MiaAnswer.VERDICT_CLARIFY,
            explanation = plan.explanation,
            clarification = MiaClarification.create(
                context = context,
                token = token,
                param = plan.param,
                reason = when (plan.reason) {
                    ClarifyReason.MISSING -> MiaClarification.REASON_MISSING
                    ClarifyReason.AMBIGUOUS -> MiaClarification.REASON_AMBIGUOUS
                    ClarifyReason.INVALID -> MiaClarification.REASON_INVALID
                },
                question = plan.explanation,
                choices = plan.choices.map { MiaChoice.create(context, label = it.label, reply = it.reply) },
            ),
        )
    }

    /** Why a calendar write would be refused, or `null` when it would not. */
    private fun calendarRefusal(sessionContext: SessionContext): MiaAnswer? {
        // ⚠ The calendar grant, read again here: a reply can complete an event after the user
        // turned Calendar off, and that revocation must hold. There is no separate write switch
        // (removed 2026-11-19): MQ-D7's card, showing the resolved row, is the gate for a write.
        if (MiaSource.CALENDAR !in sessionContext.readMiaGrants()) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I'm not allowed to use your calendar. You can turn that back on in Mia's settings.",
            )
        }
        if (CalendarSlots.defaultCalendar(sessionContext) == null) {
            return answer(
                sessionContext,
                MiaAnswer.VERDICT_NO_MATCH,
                "I don't know which calendar to use. Set a default one in Calendar first.",
            )
        }
        return null
    }

    private fun answer(
        sessionContext: SessionContext,
        verdict: String,
        explanation: String,
        hits: List<MiaHit> = emptyList(),
        action: MiaAction? = null,
        clarification: MiaClarification? = null,
    ): MiaAnswer {
        // §27: the files this answer cites become the files `previewMiaHit` may draw. ⚠ Here,
        // the one place every answer with hits is built, so no photo plan can show a row it
        // cannot draw.
        actions.cite(citedFilePaths(hits))
        return MiaAnswer.create(
            context = sessionContext.context,
            verdict = verdict,
            explanation = explanation,
            hits = hits,
            action = action,
            clarification = clarification,
        )
    }

    /** The paths of the `File` rows among [hits]: what a photo answer cites. */
    private fun citedFilePaths(hits: List<MiaHit>): List<String> =
        hits.mapNotNull { hit ->
            val target = hit.target as? DataId.StringDataId ?: return@mapNotNull null
            target.keyValue.get().takeIf { target.type.get() == File.ID }
        }

    internal companion object {
        /** Marks a candidate's canonical reply: `ref:<id>` (§25, CL-3). */
        const val CANDIDATE_PREFIX = "ref:"

        /**
         * ⚠ Deliberately generous, and deliberately the SAME for every place.
         * `Place.accuracyM` describes how precisely the *dwell* was located, not how large the
         * venue is — scaling by it would make a poor indoor fix search a wider area than a clean
         * one, which is exactly backwards. 500 m is "this neighbourhood", which is the honest
         * granularity of "photos taken at X".
         */
        const val PLACE_RADIUS_M = 500L

        /**
         * How much wider each re-run of a label / visual-search chain asks, when stale rows left
         * the verified answer short (P0g). ⚠ 20 → 80 → 200 ([QueryPlanLowering.MAX_ROWS]): at most
         * two extra rounds, and none at all in the common case where the first chain came back
         * short of its `take` and so already held every match.
         */
        const val WIDEN_FACTOR = 4

        /**
         * ⚠ Says the *shape* of the problem without naming internals. "I could not look"
         * is the honest sentence; "nothing found" would be a lie in the one direction
         * that matters.
         */
        const val UNAVAILABLE_TEXT = "I could not search your files just now."
    }
}

/**
 * What to tell the user when visual search cannot run (MQ-4, over IN-4b's four reasons).
 *
 * ⚠⚠ Each line names something the user can *do*, which is the entire reason IN-4b refused to
 * return an empty list. ⚠ Never the reason token itself: `notIndexed` is our word, and the E2g
 * fence banner already established that showing someone an internal identifier is worse than
 * saying nothing.
 */
internal fun semanticUnavailableText(reason: String, home: MiaPhotoSearchHome): String = when (home) {
    MiaPhotoSearchHome.THIS_DEVICE -> onThisDevice(reason)
    MiaPhotoSearchHome.PHOTOS_APP -> inPhotos(reason)
}

/**
 * ⚠⚠ iOS (§1.8): Mia's process binds no backend, so [SemanticSearchUnavailable.Reasons.NO_BACKEND]
 * is what it always meets there, and "this device" was wrong — Photos may hold a model and a
 * full index. Each line names Tenshu Photos, and the place in it that changes the answer.
 *
 * ⚠⚠ **"If you have Tenshu Photos installed", never a bare "Search in Photos".** Mia cannot see
 * which Tenshu apps are on the phone, and on a phone with Mia alone a bare instruction would send
 * the user into an app that is not there (App Store guideline 5.6, `docs/how-to/ios-5-6-audit.md` M6).
 * ⚠ The full name, because "Photos" alone is Apple's app on an iPhone. Each line still opens with
 * what Mia could not do, so it reads as a refusal and never as an empty result (§14.1).
 */
private fun inPhotos(reason: String): String = when (reason) {
    SemanticSearchUnavailable.Reasons.NO_CONSENT ->
        "I can't search your photos by what is in them: letting a model look at them is switched " +
            "off. That is a separate permission from Mia's own, and it belongs to the Tenshu Photos " +
            "app. If you have Tenshu Photos installed, turn on \"Search photos by description\" " +
            "there, under Settings → Models."
    // ⚠⚠ True whether or not Photos holds the model: Mia's process cannot read Photos' private
    // stores (PIO-D10), so a line that told a user who has the model to download it was wrong
    // for exactly the user it reached (seen on the iPhone 17e, 2026-11-26).
    SemanticSearchUnavailable.Reasons.NO_BACKEND ->
        "I can't search your photos by what is in them. The Tenshu Photos app does that. If you " +
            "have Tenshu Photos installed, search there, and if it finds nothing, look under " +
            "Settings → Models in Tenshu Photos."
    SemanticSearchUnavailable.Reasons.NOT_INDEXED ->
        "I can't search your photos by what is in them yet: they haven't been looked through. " +
            "The Tenshu Photos app does that. If you have Tenshu Photos installed, open it and " +
            "choose Index now, under Settings → Models."
    else -> onThisDevice(reason)
}

private fun onThisDevice(reason: String): String = when (reason) {
    // ⚠⚠ **Does NOT say "turn it on in Settings", and §14.2 is why.** This reason is IN-D3's
    // *inference* consent — two switches, realm and device, both defaulting to no — and it is
    // NOT `MiaSource.VISUAL_SEARCH`, which is granted by default and sits in Mia's own Settings
    // looking exactly like the switch this sentence used to describe. A user who followed the
    // old wording found "Photo search by appearance" already on and had nowhere left to go.
    //
    // ⚠⚠ So it names the switch that IS off, in Control's own words (`inference-service.md`
    // §32) — §13.3's rule that each line names something the user can do. ⚠ It cannot send a
    // device with no runtime to a switch that changes nothing: `photosLike` reports the missing
    // model before it reports consent.
    SemanticSearchUnavailable.Reasons.NO_CONSENT ->
        "Letting a model look at your photos is switched off for this device. That is a " +
            "separate permission from Mia's own. Turn on \"Search photos by description\" in " +
            "Control, under Settings → Models."
    SemanticSearchUnavailable.Reasons.NO_BACKEND ->
        "I don't have a model on this device that can look at your photos yet."
    SemanticSearchUnavailable.Reasons.NOT_INDEXED ->
        "I haven't looked through your photos on this device yet. Ask me again once that has run."
    SemanticSearchUnavailable.Reasons.NO_TEXT_EMBEDDING ->
        "The model on this device can tag photos but can't search them by description."
    // ⚠ A reason this build does not know about — a newer proxy, or a reason added without
    // updating this list. The generic line is the honest answer; inventing a specific one
    // would be a confident guess about a failure we do not understand (MQ-D4).
    else -> AskMiaImplementation.UNAVAILABLE_TEXT
}

/**
 * What to tell the user when the document index cannot answer (CS-D9, over CS-D2's reasons).
 *
 * ⚠⚠ Each line names what the user can do, or says plainly that nothing can be done here — the
 * reason `filesContaining` throws instead of returning an empty list. ⚠ Never the reason token.
 *
 * ⚠ One wording on every platform, unlike [semanticUnavailableText]: there is no other app on any
 * platform that holds a document index Mia cannot reach — iOS has no index at all (§10.7), so
 * `noIndex` is the true statement there, and on Android and desktop the index is Control's.
 */
internal fun contentSearchUnavailableText(
    reason: String,
    home: MiaDocumentSearchHome = MiaDocumentSearchHome.CONTROL,
): String = when (reason) {
    // ⚠⚠ Names the switch in its own words (Control's `OfferedConsents`, web Drive's Settings), NOT
    // Mia's own `DOCUMENT_TEXT` grant — which is on by default and would send the user to a switch
    // that is already on (the §14.2 mistake `semanticUnavailableText` once made).
    ContentSearchUnavailable.Reasons.NO_CONSENT -> when (home) {
        MiaDocumentSearchHome.CONTROL ->
            "Searching inside your documents is switched off for this device. That is a separate " +
                "permission from Mia's own. Turn on \"Search inside documents\" in Control, under " +
                "Settings → Models."
        // ⚠ A browser is the device here (CS6-D3), and its switch is in Drive's Settings.
        MiaDocumentSearchHome.DRIVE_ON_THE_WEB ->
            "Searching inside your documents is switched off for this browser. That is a separate " +
                "permission from Mia's own. Turn on \"Search inside documents\" in Drive, under Settings."
    }
    ContentSearchUnavailable.Reasons.NOT_INDEXED ->
        "Nothing has been indexed on this device yet, so I can't search inside your documents. " +
            "Ask me again once that has run."
    ContentSearchUnavailable.Reasons.INDEX_OUT_OF_STEP ->
        "The index of your documents on this device is being rebuilt. Ask me again once that has run."
    ContentSearchUnavailable.Reasons.NO_INDEX ->
        "This device can't search inside documents."
    ContentSearchUnavailable.Reasons.QUERY_TOO_SHORT ->
        "That's too short for me to search inside your documents. Try a longer word or phrase."
    // ⚠ A reason this build does not know: the generic line, never a confident guess.
    else -> AskMiaImplementation.UNAVAILABLE_TEXT
}
