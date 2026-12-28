package app.tenshu.mail.data

import app.tenshu.reachability.ControlReachability
import app.tenshu.reachability.ProxyHost
import app.tenshu.reachability.RealmProbe
import app.tenshu.reachability.UnreachableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.take
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.fold
import org.tenshu.mail.MailMessage
import org.tenshu.mail.client.mailService

/**
 * Mail's **one** Control-reachability engine (`:app-reachability`), built once per runtime so
 * every screen feeds one shell signal.
 *
 * ⚠ The probe detects the problem, not the reads: a reactive read against a dead transport hangs
 * rather than fails. It is the cheapest round trip there is here, one message row and one field;
 * an empty mailbox still answers, and the fold is on whether Control **replied**.
 *
 * The parameters are `calendarControlReachability`'s; see it for what each absent one costs.
 */
fun mailControlReachability(
    client: TenshuClient,
    probeScope: CoroutineScope?,
    probeIntervalMs: Long = 5_000,
    schemaSkew: StateFlow<UnreachableReason.Skew?>? = null,
    schemaFence: StateFlow<List<String>>? = null,
    schemaHold: StateFlow<List<String>>? = null,
    proxyHost: StateFlow<ProxyHost?>? = null,
    controlHasRealm: RealmProbe,
): ControlReachability = ControlReachability(
    probe = {
        try {
            client.mailService.messages.take(1)
                .select { fields(MailMessage.Field.MESSAGE_ID) }.getAll()
                .fold(onSuccess = { true }, onFailure = { false })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A dead dispatch may throw rather than fold.
            false
        }
    },
    scope = probeScope,
    probeIntervalMs = probeIntervalMs,
    transportConnected = client.proxyConnected,
    schemaSkew = schemaSkew,
    schemaFence = schemaFence,
    schemaHold = schemaHold,
    proxyHost = proxyHost,
    controlInstalled = { client.controlInstalled() },
    answered = client.proxyAnswered,
    overdue = client.proxyOverdue,
    // A store-free ping for that overdue check: frozen, not busy (§4.10).
    liveness = { client.proxyAlive() },
    // A bind still in flight at launch is Control starting, not down (§4.10).
    bindPending = { client.proxyBindPending() },
    // The phone refused to start an installed Control (vendor autostart): Blocked, not Transport.
    bindRefused = { client.proxyBindRefused() },
    controlHasRealm = controlHasRealm,
)
