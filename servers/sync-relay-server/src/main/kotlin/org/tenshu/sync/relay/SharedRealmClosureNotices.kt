package org.tenshu.sync.relay

import java.util.concurrent.ConcurrentHashMap
import org.tenshu.core.common.security.AccountClosureClaims
import org.tenshu.core.common.security.AccountClosureScope

/**
 * The newest commerce-signed **notice** of a shared-realm closure per realm, held so `standing` can show a member when
 * the folder stops being available (`shared-realm-lifecycle.md` §7.2). ⚠⚠ A notice ([AccountClosureScope.SHARED_REALM_NOTICE],
 * no proof) erases nothing anywhere; the actionable record is never kept here, since `standing` is unauthenticated.
 *
 * ⚠ In memory on purpose: the record is short-lived and commerce re-posts it every sweep, so a restart costs at most one
 * sweep without the notice, and a reopened account's record simply expires here as everywhere. Only a record whose
 * master proof the relay verified is kept, so a member is never told of an erasure the relay would not carry out.
 * The member's device checks the record against the A29 key itself; the relay vouches for nothing.
 */
class SharedRealmClosureNotices(private val nowSec: () -> Long = { System.currentTimeMillis() / 1000 }) {
    /** A notice as posted inside the actionable record, and its verified claims. */
    class Notice(val token: String, val claims: AccountClosureClaims) {
        /** Whether this is a notice of exactly [record]'s closure: its scope, its realm and its closure time. */
        fun isFor(record: AccountClosureClaims): Boolean =
            claims.scope == AccountClosureScope.SHARED_REALM_NOTICE && claims.masterProof == null &&
                claims.ownerId == record.ownerId && claims.closedAtSec == record.closedAtSec
    }

    private val notices = ConcurrentHashMap<String, Notice>()

    fun remember(notice: Notice) {
        notices.merge(notice.claims.ownerId, notice) { old, new ->
            if (new.claims.issuedAtSec >= old.claims.issuedAtSec) new else old
        }
    }

    /** [realmId]'s record while it is still valid, else `null`. */
    fun current(realmId: String): Notice? {
        val notice = notices[realmId] ?: return null
        if (nowSec() >= notice.claims.expiresAtSec) {
            notices.remove(realmId, notice)
            return null
        }
        return notice
    }

    fun forget(realmId: String) {
        notices.remove(realmId)
    }
}
