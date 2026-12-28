package app.tenshu.mia.data

import app.tenshu.mia.model.Conversation
import app.tenshu.mia.model.Hit
import app.tenshu.mia.model.MessageBody
import app.tenshu.mia.model.MiaMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import org.tenshu.sync.client.schemaFence
import org.tenshu.sync.client.schemaHold
import org.tenshu.sync.client.syncService
import org.tenshu.sync.heldServices
import kotlinx.datetime.TimeZone
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.entity.DataId
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.util.runCatchingCancellable
import org.tenshu.core.get
import org.tenshu.mia.MiaAnswer
import org.tenshu.mia.MiaHit
import org.tenshu.mia.MiaService
import org.tenshu.mia.askMia
import org.tenshu.mia.confirmMiaAction
import org.tenshu.mia.previewMiaHit
import org.tenshu.mia.replyToMia
import org.tenshu.mia.MiaChoice
import kotlin.time.Clock

/**
 * The real assistant (`mia-query-layer.md` MQ-1): every turn goes to the proxy-side query
 * layer and comes back as citations of rows that exist.
 *
 * ⚠⚠ **There is deliberately no fall-back to [MockConversationRepository] when the proxy
 * is unreachable.** A mock that invents plausible answers is worse than an error, because
 * the user cannot tell the difference — Timeline shipped exactly that shape and had to be
 * given a `NotConnectedTimelineRepository` to undo it. When Control cannot be reached,
 * Mia says so.
 *
 * ⚠ **History is in-memory for the process, and is not persisted.** MQ-D8 makes
 * transcripts device-local by default *and* requires a delete affordance in the same slice
 * that makes them durable — what someone asks is routinely more revealing than what they
 * are shown. Keeping this session-scoped honours the first half now and leaves the second
 * as one coherent later slice, rather than shipping a history nobody can clear.
 *
 * @param couldNotLook what a turn says when the proxy could not be asked at all. ⚠⚠ The default
 *   names Control because, over Binder or a socket, that is the cause the user can act on. It is
 *   **false where the proxy is this process** — iOS route 1 has no Control channel to lose — so
 *   that runtime passes its own sentence (`MiaLocalRuntime.COULD_NOT_LOOK`) rather than telling
 *   someone to go and open an app that is not involved.
 * @param deviceFenced whether this device's pull is fenced (`mia-query-layer.md` §26), `false` when
 *   unknown. The default reads the proxy's `SchemaFenceStatus` row through [client], which is right
 *   where one proxy serves the app (Control on Android and desktop). ⚠⚠ iOS route 1 passes its own
 *   runtime's verdict instead (`MiaLocalRuntime`): there every app writes that one row, so it is a
 *   sibling's as often as Mia's.
 * @param partlyBehind whether any service on this device is held, waiting for an update
 *   (`core-schema-fence-relaxation.md` §4.6), `false` when unknown. Read like [deviceFenced], and
 *   passed by iOS route 1 for the same reason. ⚠ Any service, not the one an answer read: an
 *   empty answer names no service on this side, so the note says "some of your data".
 */
class TenshuConversationRepository(
    private val client: TenshuClient,
    private val couldNotLook: String = CANNOT_REACH_CONTROL,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val timeZoneId: () -> String = { TimeZone.currentSystemDefault().id },
    private val deviceFenced: suspend () -> Boolean = { client.readDeviceFenced() },
    private val partlyBehind: suspend () -> Boolean = { client.readAnyServiceHeld() },
) : ConversationRepository {

    private val messagesFlow = MutableStateFlow<List<MiaMessage>>(emptyList())
    private val replyingFlow = MutableStateFlow(false)
    private val historyFlow = MutableStateFlow<List<Conversation>>(emptyList())

    /**
     * The token of the clarification Mia is waiting on, or `null` (`mia-query-layer.md` §25).
     *
     * ⚠⚠ While set, the next send goes to `replyToMia`, never `askMia`: the reply is read only as
     * the param asked for, and an ordinary question is never read against an open clarification.
     * Every answer resets it, and so does a confirmation, so at most the latest question is open.
     */
    private var openClarification: String? = null
    private var nextId = 1

    override fun messages(): Flow<List<MiaMessage>> = messagesFlow

    override fun replying(): Flow<Boolean> = replyingFlow

    override fun history(): Flow<List<Conversation>> = historyFlow

    override suspend fun send(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        turn(shown = trimmed, utterance = trimmed)
    }

    /**
     * A chip: the user is shown to have said [label], and [reply] is what goes to the proxy.
     * ⚠⚠ Ignored unless [token] is the open question, so a stale chip can never answer a newer
     * question it was never about.
     */
    override suspend fun answer(token: String, label: String, reply: String) {
        if (token != openClarification) return
        turn(shown = label, utterance = reply)
    }

    /**
     * "20:00 instead?" on a card (CL-D6): the reply goes against the card's own token, and the card
     * is marked replaced before the new one arrives, so it cannot be confirmed beside it.
     */
    override suspend fun alternative(token: String, label: String, reply: String) {
        messagesFlow.update { messages ->
            messages.map { message ->
                val body = message.body
                if (body is MessageBody.Confirmation && body.token == token) message.copy(body = body.copy(replaced = true)) else message
            }
        }
        openClarification = token
        turn(shown = label, utterance = reply)
    }

    private suspend fun turn(shown: String, utterance: String) {
        append(fromUser = true, body = MessageBody.Text(shown))
        replyingFlow.value = true
        try {
            append(fromUser = false, body = ask(utterance))
        } finally {
            closeAnsweredQuestions()
            replyingFlow.value = false
            recordHistory()
        }
    }

    /** Every question but the open one renders its chips disabled (CL-Q3). */
    private fun closeAnsweredQuestions() {
        val open = openClarification
        messagesFlow.update { messages ->
            messages.map { message ->
                val body = message.body
                if (body is MessageBody.Clarification && body.open && body.token != open) {
                    message.copy(body = body.copy(open = false))
                } else {
                    message
                }
            }
        }
    }

    private suspend fun ask(utterance: String): MessageBody {
        val service = runCatching { client.getService<MiaService>(MiaService.ID) }
            .getOrElse { return MessageBody.Text(couldNotLook) }

        val replyTo = openClarification
        openClarification = null
        val result = runCatchingCancellable {
            if (replyTo != null) {
                service.replyToMia(replyTo, utterance, now(), timeZoneId())
            } else {
                service.askMia(utterance, now(), timeZoneId())
            }
        }.getOrElse { return MessageBody.Text(couldNotLook) }

        val answer = (result as? TResult.Success<*>)?.value as? MiaAnswer
            ?: return MessageBody.Text(couldNotLook)

        return bodyOf(answer)
    }

    override suspend fun confirm(token: String) {
        val service = runCatching { client.getService<MiaService>(MiaService.ID) }.getOrNull()
            ?: return
        replyingFlow.value = true
        // ⚠ A confirmation closes any open question: the user has moved on to the card.
        openClarification = null
        closeAnsweredQuestions()
        try {
            val result = runCatchingCancellable { service.confirmMiaAction(token) }.getOrNull()
            val answer = (result as? TResult.Success<*>)?.value as? MiaAnswer
            // ⚠ Mark the confirmation spent BEFORE appending the acknowledgement, so the
            // button cannot be pressed again while the reply is in flight.
            // ⚠⚠ Three outcomes, and the card spends itself on each (§25.13):
            //  - `answered`: the action ran → "Done";
            //  - any other verdict: the proxy said nothing was written → "Not done";
            //  - no answer at all: the call failed in transport, possibly AFTER the write (a
            //    proxy dying mid-call, a dropped connection) → "Unknown". Reading that as "Not
            //    done" would invite the user to repeat an action that already ran (Codex review).
            markConfirmed(
                token,
                when (answer?.verdict?.get()) {
                    null -> ConfirmOutcome.UNKNOWN
                    MiaAnswer.VERDICT_ANSWERED -> ConfirmOutcome.DONE
                    else -> ConfirmOutcome.REFUSED
                },
            )
            append(
                fromUser = false,
                body = answer?.let { MessageBody.Text(it.explanation.get()) }
                    ?: MessageBody.Text(couldNotLook),
            )
        } finally {
            replyingFlow.value = false
            recordHistory()
        }
    }

    private enum class ConfirmOutcome { DONE, REFUSED, UNKNOWN }

    private fun markConfirmed(token: String, outcome: ConfirmOutcome) {
        messagesFlow.update { messages ->
            messages.map { message ->
                val body = message.body
                if (body is MessageBody.Confirmation && body.token == token) {
                    message.copy(
                        body = when (outcome) {
                            ConfirmOutcome.DONE -> body.copy(done = true)
                            ConfirmOutcome.REFUSED -> body.copy(refused = true)
                            ConfirmOutcome.UNKNOWN -> body.copy(outcomeUnknown = true)
                        },
                    )
                } else {
                    message
                }
            }
        }
    }

    private suspend fun bodyOf(answer: MiaAnswer): MessageBody {
        val hits = answer.hits.toList()
            .filterIsInstance<MiaHit>()
            .map {
                Hit(
                    target = it.target,
                    title = it.title.get(),
                    subtitle = it.subtitle.get(),
                    atMs = it.at.get(),
                )
            }

        // §25: Mia asks back, and the next send is the reply while the question is open.
        answer.clarification?.let { clarification ->
            openClarification = clarification.token.get()
            return MessageBody.Clarification(
                question = clarification.question.get(),
                choices = clarification.choices.toList().filterIsInstance<MiaChoice>().map {
                    MessageBody.Choice(label = it.label.get(), reply = it.reply.get())
                },
                token = clarification.token.get(),
            )
        }

        answer.action?.let { action ->
            return MessageBody.Confirmation(
                title = action.title.get(),
                detail = action.detail.get(),
                token = action.token.get(),
                alternatives = action.alternatives.toList().filterIsInstance<MiaChoice>().map {
                    MessageBody.Choice(label = it.label.get(), reply = it.reply.get())
                },
            )
        }

        return when (answer.verdict.get()) {
            // ⚠ Three verdicts, three sentences. Collapsing "I did not understand" into
            // "nothing found" tells the user their question was fine when it was not, and
            // collapsing "I could not look" into it is worse: it asserts an absence we
            // never established.
            //
            // ⚠⚠ **The suffix below is why a refusal must never arrive as `ANSWERED`.** This
            // reads the verdict and nothing else — it cannot tell a description of a search
            // ("Searched your files for …") from a refusal to run one ("I don't know a place
            // called …"), so an `ANSWERED` carrying the second produced *"I don't know a place
            // called “paris” … — nothing matched."* on a real device (§14.1). Fixed on the
            // producing side, in `AskMiaImplementation.placeJoin`; recorded here because this
            // is the line that makes the verdict load-bearing.
            //
            // ⚠⚠ **A fenced device answers from a store it knows has stopped filling** (§26). Its
            // reads still run, so without this an empty one asserts an absence the device never
            // got the chance to check: on an iPhone fenced for a week, "where was I last friday"
            // read "nothing matched" while the moments sat in the realm unreceived. Read only for
            // an answered verdict, the one that claims to have looked.
            MiaAnswer.VERDICT_ANSWERED -> {
                val behind = deviceFenced()
                // A held service's rows stop at the last block this build could read, so its
                // answers are behind in the same way. The fence says more and goes first.
                val partly = !behind && partlyBehind()
                // The sentences appended below bring their own full stop; web trims the same way
                // (`web/mia/src/components/Answer.tsx`). A bare caption keeps the planner's text.
                val explanation = answer.explanation.get()
                val sentence = explanation.trim().trimEnd('.')
                when {
                    hits.isEmpty() && behind -> MessageBody.Text("$sentence. Nothing matched here, but $FENCED_NOTE")
                    hits.isEmpty() && partly -> MessageBody.Text("$sentence. Nothing matched here, but $HELD_NOTE")
                    hits.isEmpty() -> MessageBody.Text("$sentence. Nothing matched.")
                    partly -> MessageBody.Citations(caption = "$sentence. $HELD_NOTE_WITH_HITS", hits = hits)
                    behind -> MessageBody.Citations(caption = "$sentence. $FENCED_NOTE_WITH_HITS", hits = hits)
                    else -> MessageBody.Citations(caption = explanation, hits = hits)
                }
            }

            else -> MessageBody.Text(answer.explanation.get())
        }
    }

    /**
     * §27: through `previewMiaHit`, never the file service. ⚠ Empty bytes and a failure both keep
     * the glyph: the row is cited either way, and there is nothing for the user to act on.
     */
    override suspend fun preview(hit: Hit, sizePx: Int): ByteArray? {
        val target = hit.target as? DataId.StringDataId ?: return null
        if (hit.typeId != FILE_TYPE_ID) return null
        val service = runCatching { client.getService<MiaService>(MiaService.ID) }.getOrNull() ?: return null
        val result = runCatchingCancellable {
            service.previewMiaHit(FILE_TYPE_ID, target.keyValue.get(), sizePx, sizePx)
        }.getOrNull()
        return ((result as? TResult.Success<*>)?.value as? TByteArray)?.get()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun note(text: String) {
        append(fromUser = false, body = MessageBody.Text(text))
        recordHistory()
    }

    private fun append(fromUser: Boolean, body: MessageBody) {
        messagesFlow.update {
            it + MiaMessage(
                id = "message-${nextId++}",
                at = kotlin.time.Instant.fromEpochMilliseconds(now()),
                fromUser = fromUser,
                body = body,
            )
        }
    }

    /** One conversation per session, kept current as the thread grows. */
    private fun recordHistory() {
        val messages = messagesFlow.value
        val opening = messages.firstOrNull { it.fromUser }?.body as? MessageBody.Text ?: return
        historyFlow.value = listOf(
            Conversation(
                id = "session",
                startedAt = messages.first().at,
                title = opening.text,
                messages = messages,
            )
        )
    }

    companion object {
        /**
         * ⚠ Names the cause the user can act on. "Mia is unavailable" would be true of a
         * bug too; the overwhelmingly common case is that Control is not running or this
         * device is not paired.
         */
        const val CANNOT_REACH_CONTROL =
            "I can't reach Control right now, so I can't look anything up."

        /**
         * ⚠ Names no app (`core-schema-skew-surface.md` `UnreachableReason.Fenced`): which binary
         * to update depends on who hosts the runtime (Control on Android and desktop, the apps
         * themselves on iOS route 1), and Mia does not read that here. Saying the device is behind
         * is true everywhere; naming the wrong app sends someone to update something current.
         */
        const val FENCED_NOTE =
            "this device has stopped receiving changes until it's updated, so it may not have it yet."

        const val FENCED_NOTE_WITH_HITS =
            "This device has stopped receiving changes until it's updated, so newer items may be missing."

        /** ⚠ "Some": a hold is of one kind of data, and which one an answer read is not known here. */
        const val HELD_NOTE =
            "some of your data on this device is waiting for an update, so it may not have it yet."

        const val HELD_NOTE_WITH_HITS =
            "Some of your data on this device is waiting for an update, so newer items may be missing."

        /** `File.ID`, spelled here as the glyph switch spells type ids: Mia's client links no file service. */
        internal const val FILE_TYPE_ID = "tenshu/file"

        /** How long a turn waits for the fence row before answering without it. */
        internal const val FENCE_READ_TIMEOUT_MS = 2_000L
    }
}

/**
 * Whether this device's pull is fenced, from the proxy's `SchemaFenceStatus` row.
 *
 * ⚠⚠ `false` for "not known" (no row yet, a failed read, a slow one), never `true`: the note claims
 * the store is behind, and asserting that without the verdict is the same unchecked claim it exists
 * to stop "nothing matched" from making.
 */
internal suspend fun TenshuClient.readDeviceFenced(): Boolean =
    runCatchingCancellable {
        withTimeoutOrNull(TenshuConversationRepository.FENCE_READ_TIMEOUT_MS) {
            syncService.schemaFence().first()
        }?.fenced?.get() == true
    }.getOrDefault(false)

/**
 * Whether the proxy holds any service, from its `SchemaHoldStatus` row. `false` for "not known",
 * as [readDeviceFenced] and for its reason. ⚠ Every held service on the device, not only those
 * Mia's client declares: the planner reads services this app links no client for.
 */
internal suspend fun TenshuClient.readAnyServiceHeld(): Boolean =
    runCatchingCancellable {
        withTimeoutOrNull(TenshuConversationRepository.FENCE_READ_TIMEOUT_MS) {
            syncService.schemaHold().first()
        }?.heldServices().orEmpty().isNotEmpty()
    }.getOrDefault(false)
