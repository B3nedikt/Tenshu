package app.tenshu.sdk.internal

import org.tenshu.sync.common.RecordedVersionCap

/**
 * The services the website records below the version it declares (`core-schema-evolution.md` §7.12),
 * because the site ships ahead of the released apps and a realm raised past what an app knows stops
 * that app from receiving anything.
 *
 * An entry holds only while the released apps are behind: drop it once they declare the version.
 * It lowers two things a write says, the realm's epoch row and the stamp of each block
 * (`BlockStampScope`): an app is stopped by either.
 *
 * ⚠⚠ Literals, not constants: `scripts/check-web-schema-versions.py` reads this file before an apex
 * image is built, and refuses a site that is ahead of the apps without an entry here, or an entry
 * whose service changed an existing layout.
 */
internal val WebVersionCaps: List<RecordedVersionCap> = listOf(
    RecordedVersionCap("tenshu/photo/service", version = 3, typesSince = setOf("tenshu/photo/caption")),
    RecordedVersionCap("tenshu/timeline/service", version = 1, typesSince = setOf("tenshu/timeline/transitStops")),
    // Only operations and properties computed on read moved in these two, and neither reaches another device.
    RecordedVersionCap("tenshu/file/service", version = 5, typesSince = emptySet()),
    RecordedVersionCap("tenshu/calendar/service", version = 1, typesSince = emptySet()),
    // v2 added the segment index, and the browser writes no segmented content: it holds a file as
    // one array. The other four are device-local rows and errors added under v1, which no block holds.
    RecordedVersionCap(
        "tenshu/sync/service",
        version = 1,
        typesSince = setOf(
            "tenshu/sync/fileSegmentIndexPayload",
            "tenshu/sync/fileSegmentRef",
            "tenshu/sync/heldBlock",
            "tenshu/sync/schema/holdStatus",
            "tenshu/sync/service/error/readNeedsUpdate",
            "tenshu/sync/service/error/serviceHeld",
        ),
    ),
    RecordedVersionCap(
        "tenshu/inference/service",
        version = 9,
        typesSince = setOf("tenshu/inference/featureSetupState", "tenshu/inference/modelDownloadUnderWay"),
    ),
    RecordedVersionCap(
        "tenshu/mapRegion/service",
        version = 1,
        typesSince = setOf(
            "tenshu/mapRegion/service/error/placeSearchUnavailable",
            "tenshu/mapRegion/service/placeCandidate",
        ),
    ),
    // ⚠ `tenshu/mail/syncResult` changed too. It is what `SyncMail` returns and is never stored, which
    // the check is told by name (`RETURNED_ONLY` in the script).
    // ⚠⚠ Holds only while the browser has no mail server and no attachment store (`MailPlugin`): with
    // either, a write could put values into the old layouts that the released apps misread.
    RecordedVersionCap(
        "tenshu/mail/service",
        version = 1,
        typesSince = setOf(
            "tenshu/mail/account",
            "tenshu/mail/accountChange",
            "tenshu/mail/inboxKey",
            "tenshu/mail/listing",
            "tenshu/mail/threadDigest",
            "tenshu/mail/threadIndexState",
            "tenshu/mail/view",
            "tenshu/mail/viewTotals",
        ),
    ),
)
