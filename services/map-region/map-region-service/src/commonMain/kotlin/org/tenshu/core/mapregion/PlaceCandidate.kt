package org.tenshu.core.mapregion

import org.tenshu.core.Composite
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.number.TInteger
import org.tenshu.core.number.toTInteger
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.core.toTString

/**
 * One answer of [ForwardGeocode]: a place a name may mean, with the **area** it covers
 * (`photos-feature-onboarding.md` §19). The app matches that area against the photos on the device;
 * nothing about the photos is in the question.
 *
 * [kind] is the geocoder's coarse class (`city`, `town`, `village`, `district`, `county`, `state`,
 * `country`, `street`, `house`, `other`). The area is an E7 box; a geocoder that gave only a point
 * gets a box sized by [kind] proxy-side, so the app never has to guess.
 */
interface PlaceCandidate : Composite {

    override val schema: CompositeSchema get() = Schema

    /** The place's own name, in the language asked for where the geocoder has one. */
    val name: TString get() = getField(Fields.NAME)

    val kind: TString get() = getField(Fields.KIND)

    /** ISO 3166-1 alpha-2, upper case, blank when unknown. */
    val countryCode: TString get() = getField(Fields.COUNTRY_CODE)

    /** The country's name, for "Lisbon, Portugal"; blank when unknown. */
    val country: TString get() = getField(Fields.COUNTRY)

    val minLatE7: TInteger get() = getField(Fields.MIN_LAT_E7)
    val minLngE7: TInteger get() = getField(Fields.MIN_LNG_E7)
    val maxLatE7: TInteger get() = getField(Fields.MAX_LAT_E7)
    val maxLngE7: TInteger get() = getField(Fields.MAX_LNG_E7)

    companion object {
        const val ID = "${MapRegionService.ID}/placeCandidate"

        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Fields.NAME)
                string(Fields.KIND)
                string(Fields.COUNTRY_CODE)
                string(Fields.COUNTRY)
                int(Fields.MIN_LAT_E7)
                int(Fields.MIN_LNG_E7)
                int(Fields.MAX_LAT_E7)
                int(Fields.MAX_LNG_E7)
            },
        )

        fun create(
            context: TContext,
            name: String,
            kind: String,
            countryCode: String,
            country: String,
            minLatE7: Long,
            minLngE7: Long,
            maxLatE7: Long,
            maxLngE7: Long,
        ): PlaceCandidate = context.create(
            type = ID,
            fields = listOf(
                name.toTString(context),
                kind.toTString(context),
                countryCode.toTString(context),
                country.toTString(context),
                minLatE7.toTInteger(context),
                minLngE7.toTInteger(context),
                maxLatE7.toTInteger(context),
                maxLngE7.toTInteger(context),
            ),
        )
    }

    object Fields {
        const val NAME = "$ID/name"
        const val KIND = "$ID/kind"
        const val COUNTRY_CODE = "$ID/countryCode"
        const val COUNTRY = "$ID/country"
        const val MIN_LAT_E7 = "$ID/minLatE7"
        const val MIN_LNG_E7 = "$ID/minLngE7"
        const val MAX_LAT_E7 = "$ID/maxLatE7"
        const val MAX_LNG_E7 = "$ID/maxLngE7"
    }
}
