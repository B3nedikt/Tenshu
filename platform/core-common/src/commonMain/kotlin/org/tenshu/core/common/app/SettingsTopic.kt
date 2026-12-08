package org.tenshu.core.common.app

import org.tenshu.core.core.TContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.get

/**
 * A setup page another app may send the user to (`control-settings-topics.md` ST-D1, ST-D2).
 *
 * ⚠⚠ **A closed allowlist, and adding a member is the security review.** Every topic here is a page
 * where landing the user is harmless: it shows a cost and waits for a tap (ST-D4). Recovery, pairing,
 * device removal, account deletion, keys and app permissions are **never** topics, because landing a
 * user on one is itself an attack aid. `SettingsTopicTest` pins the whole list.
 *
 * ⚠ The address is the topic, never an app or a screen (ST-D1). Which app owns a topic is a
 * per-platform answer the proxy gives (`SettingsTopicRoutes`), because on iOS the owner is Photos or
 * Maps rather than Control.
 *
 * ⚠ A topic carries no caller text. The only arguments are ids, checked against [ID_PATTERN], so a
 * receiving page can never be made to display something the caller wrote.
 */
sealed interface SettingsTopic {

    /** The wire key, e.g. `maps.offline` or `models.capability/petRecognition`. */
    val key: String

    /** Control → Offline maps. */
    data object OfflineMaps : SettingsTopic {
        override val key: String = OFFLINE_MAPS
    }

    /** Offline maps with one region pinned at the top (ST-5). */
    data class OfflineMapsRegion(val regionId: String) : SettingsTopic {
        override val key: String get() = "$OFFLINE_MAPS/$regionId"
    }

    /** Control → Models (Photos → Models on iOS, ST-4). */
    data object Models : SettingsTopic {
        override val key: String = MODELS
    }

    /** One model feature's page. [capabilityId] is an `InferenceCapability.id`. */
    data class ModelCapability(val capabilityId: String) : SettingsTopic {
        override val key: String get() = "$MODEL_CAPABILITY/$capabilityId"
    }

    /** Control → Services, where storage is set up. */
    data object Storage : SettingsTopic {
        override val key: String = STORAGE
    }

    /** The `DataId` to hand to `openTarget`. */
    fun toDataId(context: TContext? = null): DataId =
        DataId.StringDataId.create(context = context, type = TYPE, keyValue = key)

    companion object {
        /**
         * The `DataId` type of every topic. ⚠ Not a schema id: nothing is stored under it, and the
         * proxy routes on it before anything else (`OpenTargetImplementation`).
         */
        const val TYPE: String = "tenshu/settings/topic"

        private const val OFFLINE_MAPS = "maps.offline"
        private const val MODELS = "models"
        private const val MODEL_CAPABILITY = "models.capability"
        private const val STORAGE = "storage"

        /**
         * What an id argument may contain. ⚠ No `/`, so a key has exactly one shape per topic, and
         * nothing a page could render as prose.
         */
        private val ID_PATTERN = Regex("[A-Za-z0-9._-]{1,64}")

        /** The topic [target] names, or `null` when it is not a topic this build allows. */
        fun parse(target: DataId): SettingsTopic? {
            if (target.type.get() != TYPE) return null
            val key = (target as? DataId.StringDataId)?.keyValue?.get() ?: return null
            return parse(key)
        }

        /** The topic [key] names, or `null` for anything off the allowlist. */
        fun parse(key: String): SettingsTopic? {
            when (key) {
                OFFLINE_MAPS -> return OfflineMaps
                MODELS -> return Models
                STORAGE -> return Storage
            }
            val slash = key.indexOf('/')
            if (slash < 0) return null
            val head = key.substring(0, slash)
            val id = key.substring(slash + 1).takeIf { ID_PATTERN.matches(it) } ?: return null
            return when (head) {
                OFFLINE_MAPS -> OfflineMapsRegion(id)
                MODEL_CAPABILITY -> ModelCapability(id)
                else -> null
            }
        }
    }
}

/**
 * Which app owns a topic's page **on this platform**, or `null` when nothing useful is behind it
 * here (ST-D6). Bound by each platform's proxy wiring; an unbound route refuses every topic with
 * `NO_HANDLER`, which callers read as "use the plain Open Control route".
 */
fun interface SettingsTopicRoutes {
    fun ownerOf(topic: SettingsTopic): String?

    companion object {
        /** Control's realm-wide `appId` (CO-D4), the owner of every topic on Android and macOS. */
        const val CONTROL_APP_ID: String = "app.tenshu.control"

        /** No topic is routed. iOS until ST-4, and Windows until it can check who is in front. */
        val NONE: SettingsTopicRoutes = SettingsTopicRoutes { null }

        /** Control owns every topic (Android and macOS). */
        val CONTROL: SettingsTopicRoutes = SettingsTopicRoutes { CONTROL_APP_ID }

        /** Photos' realm-wide `appId`: on iOS it owns the Models screen (Q2, ST-4). */
        const val PHOTOS_APP_ID: String = "app.tenshu.photos"

        /**
         * iOS under route 1 (ST-4): model topics go to Photos, which owns Settings → Models there.
         * ⚠ Map topics wait for the shared-store proof (ST-5), and storage stays on the plain
         * `tenshu-control://services` route, because Control on iOS is not a registered app.
         */
        val IOS: SettingsTopicRoutes = SettingsTopicRoutes { topic ->
            when (topic) {
                SettingsTopic.Models, is SettingsTopic.ModelCapability -> PHOTOS_APP_ID
                else -> null
            }
        }
    }
}

/**
 * Opens a settings topic in whichever app owns it on this device (`control-settings-topics.md`). Bound
 * only where topics are routed (Android, macOS); a caller with none bound draws no button.
 */
fun interface SettingsTopicOpener {
    suspend fun open(topic: SettingsTopic): OpenTargetResult

    companion object {
        /** The production opener: `openTarget` through Control, with this platform's launch performer. */
        fun overControl(client: org.tenshu.core.common.TenshuClient, performLaunch: LaunchPerformer): SettingsTopicOpener {
            val opener = ControlTargetOpener(client = client, performLaunch = performLaunch)
            return SettingsTopicOpener { topic -> opener.open(topic.toDataId()) }
        }
    }
}

/**
 * Why a topic did not open (CO-D7: a tap that does nothing must say why). A kind rather than a
 * sentence, so each shell says it in the device's language.
 */
enum class SettingsTopicFailure {
    UNREACHABLE,

    /** ⚠⚠ An older Control that does not know settings topics: never "this feature does not exist". */
    OLD_CONTROL,
    NOT_IN_FRONT,
    OTHER,
    ;

    companion object {
        /** `null` when the page opened. */
        fun of(result: OpenTargetResult): SettingsTopicFailure? = when (result) {
            OpenTargetResult.Delivered, OpenTargetResult.LaunchRequested -> null
            OpenTargetResult.Unreachable -> UNREACHABLE
            is OpenTargetResult.Refused -> when (result.reason) {
                org.tenshu.core.app.OpenTargetUnavailable.Reasons.NO_HANDLER -> OLD_CONTROL
                org.tenshu.core.app.OpenTargetUnavailable.Reasons.NOT_PERMITTED -> NOT_IN_FRONT
                else -> OTHER
            }
        }
    }
}

