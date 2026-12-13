package org.tenshu.mia.proxy

/**
 * Where the *Search inside documents* switch is, **as Mia's `noConsent` sentence names it**
 * (`drive-content-search.md` §16.3, §27.6). The twin of [MiaPhotoSearchHome] for the document index.
 */
enum class MiaDocumentSearchHome {
    /** Android and desktop: Control's Settings → Models holds the switch. */
    CONTROL,

    /**
     * A browser (§27, CS6-D3): there is no Control in a tab, and the switch is in Drive's own
     * Settings on the web.
     */
    DRIVE_ON_THE_WEB,
}
