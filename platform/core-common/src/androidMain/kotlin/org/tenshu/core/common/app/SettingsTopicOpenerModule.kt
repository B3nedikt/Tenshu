package org.tenshu.core.common.app

import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Binds this app's [SettingsTopicOpener] (`control-settings-topics.md`). Every first-party Android app
 * includes it beside its client wiring; it needs the app's `TenshuClient`.
 *
 * ⚠ Control answers with a launch ticket, and the app fires it on the user's tap, because only the
 * app in front may start an activity (`fireLaunchTicket`).
 */
val settingsTopicOpenerModule: Module = module {
    single<SettingsTopicOpener> {
        SettingsTopicOpener.overControl(
            client = get(),
            performLaunch = LaunchPerformer { ticketId -> fireLaunchTicket(ticketId) },
        )
    }
}
