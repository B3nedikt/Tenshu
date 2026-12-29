package org.tenshu.mapregion.proxy.executor

import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.collection.list.toTList
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.mapregion.ForwardGeocode
import org.tenshu.core.mapregion.PlaceCandidate
import org.tenshu.core.mapregion.PlaceSearchUnavailableError
import org.tenshu.core.TenshuException
import org.tenshu.core.number.TInteger
import org.tenshu.mapregion.proxy.ProxyReverseGeocoderEgress
import kotlin.math.roundToLong

/**
 * Looks a place's **name** up through the proxy's geocoding egress (`photos-feature-onboarding.md`
 * §19) and answers up to `limit` [PlaceCandidate]s, each with its E7 box.
 *
 * ⚠⚠ **The switch is enforced here, where the words leave.** [allowed] decides per caller (Control
 * wires Photos' own device switch); `null` (a platform that wires nothing) or `false` throws
 * [PlaceSearchUnavailableError] ([PlaceSearchUnavailableError.REFUSED]) **without calling the
 * geocoder**, so no other app can ride Photos' consent and a Photos build with a bug cannot send without
 * it. An unconfigured geocoder or an unreachable host throws it too ([PlaceSearchUnavailableError.UNREACHABLE]):
 * ⚠ an empty list means only that the geocoder found nothing, so the app may say so. Blank words are
 * an empty list, answered before the switch is read.
 */
internal class ForwardGeocodeImplementation(
    private val geocoder: ProxyReverseGeocoderEgress?,
    private val allowed: (suspend (SessionContext) -> Boolean)?,
) : AsyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override suspend fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?,
    ): T {
        val context = sessionContext.context
        val none = emptyList<PlaceCandidate>().toTList(context) as T

        val wordsT: TString = params.read(ForwardGeocode.Params.WORDS)
        val languageT: TString = params.read(ForwardGeocode.Params.LANGUAGE)
        val limitT: TInteger = params.read(ForwardGeocode.Params.LIMIT)
        val words = wordsT.get().trim().take(MAX_WORDS_CHARS).trim()
        if (words.isEmpty()) return none

        val gate = allowed ?: throw unavailable(sessionContext, PlaceSearchUnavailableError.REFUSED)
        if (!gate(sessionContext)) throw unavailable(sessionContext, PlaceSearchUnavailableError.REFUSED)

        val limit = limitT.get().coerceIn(1L, ForwardGeocode.MAX_LIMIT).toInt()
        val places = geocoder?.search(words, languageT.get(), limit)
            ?: throw unavailable(sessionContext, PlaceSearchUnavailableError.UNREACHABLE)

        return places.take(limit).map { p ->
            PlaceCandidate.create(
                context = context,
                name = p.name,
                kind = p.kind,
                countryCode = p.countryCode,
                country = p.country,
                minLatE7 = (p.minLat * 1e7).roundToLong(),
                minLngE7 = (p.minLng * 1e7).roundToLong(),
                maxLatE7 = (p.maxLat * 1e7).roundToLong(),
                maxLngE7 = (p.maxLng * 1e7).roundToLong(),
            )
        }.toTList(context) as T
    }

    private fun unavailable(sessionContext: SessionContext, reason: String) =
        TenshuException(PlaceSearchUnavailableError.create(sessionContext.context, reason))

    internal companion object {
        /** The longest place name that leaves the device; anything longer is cut, not refused. */
        const val MAX_WORDS_CHARS = 100
    }
}
