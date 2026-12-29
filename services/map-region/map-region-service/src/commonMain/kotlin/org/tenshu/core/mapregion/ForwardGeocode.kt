package org.tenshu.core.mapregion

import org.tenshu.core.Operation
import org.tenshu.core.TResult
import org.tenshu.core.asTaskInteractor
import org.tenshu.core.collection.list.TList
import org.tenshu.core.core.findOperation
import org.tenshu.core.request.RequestObject
import org.tenshu.core.schema.OperationSchema
import org.tenshu.core.schema.int
import org.tenshu.core.schema.listType
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.schema.toType
import org.tenshu.core.trait.IoOperation
import org.tenshu.core.trait.TerminalOperation

/**
 * **A forward lookup of a place's name** (`photos-feature-onboarding.md` §19, PM-D2): the [words] the
 * user typed go to the geocoder through Control's egress, and up to [limit] [PlaceCandidate]s come
 * back, best first, each with its area.
 *
 * ⚠⚠ Words in, places out: there is no coordinate parameter, so this op cannot look up where a photo
 * was taken. ⚠⚠ The proxy answers only a caller whose own device switch is on (Photos' *Find places
 * by name online*), and fails with [PlaceSearchUnavailableError] otherwise: the switch is enforced
 * where the words leave, not only where they are typed. ⚠ An empty list means the geocoder found
 * nothing; could-not-look is always the error, never an empty list.
 */
suspend fun MapRegionService.forwardGeocode(
    words: String,
    language: String,
    limit: Long,
): TResult<TList<PlaceCandidate>> =
    findOperation<ForwardGeocode>(ForwardGeocode.ID)
        .forwardGeocode(words, language, limit)
        .asTaskInteractor<TList<PlaceCandidate>>()
        .execute()

interface ForwardGeocode : Operation {

    override val schema: OperationSchema get() = Schema

    fun forwardGeocode(words: String, language: String, limit: Long): RequestObject

    companion object {
        const val ID = "${MapRegionService.ID}/forwardGeocode"

        /** The most candidates a caller may ask for. */
        const val MAX_LIMIT = 10L

        val Schema = operation(
            id = ID,
            receiver = MapRegionService.Schema.toType(),
            params = {
                string(Params.WORDS)
                string(Params.LANGUAGE)
                int(Params.LIMIT)
            },
            returnType = listType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }

    object Params {
        const val WORDS = "$ID/words"
        const val LANGUAGE = "$ID/language"
        const val LIMIT = "$ID/limit"
    }
}
