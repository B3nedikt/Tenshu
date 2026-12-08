package org.tenshu.file.proxy

import org.tenshu.core.common.proxy.SessionContext

/**
 * What the preview backfill (`suite-sync-status.md` §14.2, SS-4b) needs from outside
 * `:file-service-proxy`, supplied by the runtime that runs the pass — Control on Android and desktop,
 * Photos' own runtime on iOS. Composition across services is the host's job (`MediaLibrarySeams`'
 * rule): the catch-up is the sync service's, and the status row is the photo service's.
 *
 * ⚠⚠ Null at the factory means **the pass does not run** on that runtime — the op is a no-op, never a
 * pass with a silent default. A default `catchingUp = { false }` would let it count a moving total,
 * and a default `publish = {}` would download a library with nothing saying so.
 *
 * @property catchingUp whether this runtime is pulling rows in (`SyncCatchUp.catchingUp`).
 * @property publish writes the status line's figures. `counts == null` means "keep the last counts,
 *   change the reason" — a waiting run does not walk.
 */
class LargePreviewBackfillSeams(
    val catchingUp: (sessionContext: SessionContext) -> Boolean,
    val publish: suspend (
        sessionContext: SessionContext,
        state: LargePreviewBackfill.State,
        counts: LargePreviewBackfill.Counts?,
        nowMillis: Long,
    ) -> Unit,
)
