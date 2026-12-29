package org.tenshu.inference

/**
 * The feature [this] works only inside, or `null`. Scans and images are read into the document index
 * and found from it, so *Read text in scans and images* with *Search inside documents* off reads
 * nothing (`drive-content-search.md` §26.6).
 *
 * ⚠⚠ One rule for every writer of consent: Control's switches and the proxy's [setUpFeatures] both
 * turn the prerequisite on first (`photos-feature-onboarding.md` §5).
 */
val InferenceCapability.prerequisite: InferenceCapability?
    get() = when (this) {
        InferenceCapability.TEXT_IN_IMAGES -> InferenceCapability.TEXT_IN_DOCUMENTS
        else -> null
    }
