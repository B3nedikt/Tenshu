package app.tenshu.ui.background

/**
 * Makers whose Android stops or blocks background apps beyond what stock Android does: the ones
 * dontkillmyapp.com ranks worst. Samsung is on it for "sleeping apps", which has no autostart screen
 * but lives on the app's own battery page.
 *
 * ⚠ A heuristic by maker, deliberately not by whether a vendor settings screen resolves: those
 * screens rot with every skin release, and a renamed one would silently drop exactly the phones
 * that need the question most. A false positive costs one dismissible question.
 */
private val RESTRICTIVE_MAKERS = setOf(
    "xiaomi", "redmi", "poco",
    "huawei", "honor",
    "oppo", "oneplus", "realme",
    "vivo", "iqoo",
    "samsung", "meizu", "asus",
)

/** Whether a phone by [manufacturer] / [brand] (Android's `Build` values) is known to stop background apps. */
fun isRestrictiveMaker(manufacturer: String, brand: String): Boolean =
    manufacturer.trim().lowercase() in RESTRICTIVE_MAKERS || brand.trim().lowercase() in RESTRICTIVE_MAKERS
