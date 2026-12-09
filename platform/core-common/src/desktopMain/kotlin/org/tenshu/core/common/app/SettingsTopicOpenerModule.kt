package org.tenshu.core.common.app

import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * Binds this app's [SettingsTopicOpener] on **macOS only** (`control-settings-topics.md`). Every
 * first-party desktop app includes it beside its client wiring; it needs the app's `TenshuClient`.
 *
 * ⚠ Control on Windows routes no topic yet, so nothing is bound there and callers fall back to their
 * plain route. ⚠ Control launches and raises itself on desktop, so there is never a ticket to fire.
 */
val settingsTopicOpenerModule: Module = module {
    if (System.getProperty("os.name").orEmpty().startsWith("Mac", ignoreCase = true)) {
        single<SettingsTopicOpener> {
            SettingsTopicOpener.overControl(client = get(), performLaunch = LaunchPerformer { false })
        }
    }
}
