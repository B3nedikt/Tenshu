package org.tenshu.sdk.ios

import org.tenshu.core.common.app.SettingsTopic
import app.tenshu.photos.ui.setup.ModelSetup
import org.tenshu.inference.InferenceCapability

/**
 * A settings topic Photos opens itself on iOS (`control-settings-topics.md` ST-4): Settings → Models,
 * or one feature on it when [capability] is set.
 *
 * ⚠ Photos owns Models under route 1 (Q2), so a model topic from another app arrives here as a
 * `tenshu-photos://open?…` URL, and Photos' own status lines open the same screen with no URL at all.
 */
data class PhotosModelsTopic(val capability: InferenceCapability?)

/**
 * The model topic a URL names, or `null` for anything else: a row target, another topic, a feature
 * this build does not know, or a URL that is not ours at all. ⚠ Null is "not for me", never an error.
 */
fun photosModelsTopicFrom(url: String): PhotosModelsTopic? {
    val target = decodeOpenTargetUrl(url) ?: return null
    if (target.type != SettingsTopic.TYPE) return null
    return when (val topic = SettingsTopic.parse(target.key)) {
        SettingsTopic.Models -> PhotosModelsTopic(capability = null)
        is SettingsTopic.ModelCapability ->
            InferenceCapability.entries.firstOrNull { it.id == topic.capabilityId }?.let { PhotosModelsTopic(it) }
        else -> null
    }
}

/** The words on the button under a status line Photos can fix itself (`ModelSetup.BUTTON_THIS_APP`). */
fun photosModelsButton(): String = ModelSetup.BUTTON_THIS_APP
