package app.tenshu.control.di

import org.tenshu.core.common.proxy.ClientRegistry
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Source audit over all three `PlatformProxyModule`s: **every statement of a host's session
 * initialisation sits in one of the three parts of [SessionInitParts], and which part is pinned
 * here** (`sync-runtime-process-owner.md` §6 test 12 and §10, the classification).
 *
 * ⚠⚠ The initialisation hook starts the sync engine and is not driven from a test, and a call in
 * the wrong part fails silently: an observer that is missing from the context that ingests leaves
 * rows in the store that nothing derives from, and a duty that runs on every session exists once
 * per connected app. So the parts are checked where they are visible, in source text.
 *
 * What is checked is **membership**, not the text of a call: the hook's body is split into its
 * top-level statements, each of which must be a `parts.perContext { }`, `parts.perClient { }` or
 * `parts.perProcess { }` block (or a bare DI lookup), and the statements inside each block are
 * compared, in order, with the list below. A statement is named by its first line.
 *
 * The same lists pin the **order** of the hook, which the split was required to keep.
 */
class SessionInitPartsWiringTest {

    @Test
    fun `every statement of a host's session initialisation is in its pinned part`() {
        val problems = HOSTS.flatMap { (host, path, expected) ->
            val module = File(path)
            // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
            assertTrue(module.isFile, "the $host PlatformProxyModule moved; this test is no longer guarding.")
            val scan = scanInitHook(module.readText())
            val pinned = expected.trimIndent().lines().filter { it.isNotBlank() }
            buildList {
                scan.problems.forEach { add("$host: $it") }
                // ⚠ Anti-vacuity again: a hook the scan cannot read has no statements to compare.
                if (scan.statements.count { it.startsWith("context | ") } < 10) {
                    add("$host: the scan found almost nothing in the per-context part; it is stale.")
                }
                if (scan.statements != pinned) {
                    (scan.statements - pinned.toSet()).forEach { add("$host: not in this test's list: `$it`") }
                    (pinned - scan.statements.toSet()).forEach { add("$host: in this test's list and not in the hook: `$it`") }
                    if (scan.statements.toSet() == pinned.toSet()) add("$host: the same statements, in a different order.")
                    add("$host: the hook as it stands, for the list in this test:\n" + scan.statements.joinToString("\n") { "        $it" })
                }
            }
        }

        assertTrue(
            problems.isEmpty(),
            "A host's session initialisation changed, or a statement of it is unclassified.\n" +
                "Every call there belongs to one part, chosen deliberately:\n" +
                "  per context: what any context that saves or ingests needs (observers, mergers, initSyncService);\n" +
                "  per client:  what only an app's session needs; it never runs on the system session;\n" +
                "  per process: what must exist once (schedules, holders, tick hooks, collectors).\n" +
                "Put the call inside the matching `parts.perContext { }` / `parts.perClient { }` / `parts.perProcess { }`\n" +
                "block in ALL THREE PlatformProxyModule.kt, add its first line to the host's list in\n" +
                "SessionInitPartsWiringTest, and add a row to docs/proposals/sync-runtime-process-owner.md §10.\n\n" +
                problems.joinToString("\n"),
        )
    }

    @Test
    fun `the per-client part never runs on the system session, and the per-process part runs there alone on a host that mints one`() {
        fun ran(clientId: String?, hostMintsSystemSession: Boolean): List<String> = buildList {
            val parts = SessionInitParts(clientId, hostMintsSystemSession)
            parts.perContext { add("context") }
            parts.perClient { add("client") }
            parts.perProcess { add("process") }
        }

        // A host with a system session: the process's work is installed once, on that session.
        assertEquals(listOf("context", "process"), ran(ClientRegistry.SYSTEM_CLIENT_ID, hostMintsSystemSession = true))
        assertEquals(listOf("context", "client"), ran("app.tenshu.drive", hostMintsSystemSession = true))
        // A host without one: nothing outlives the sessions, so each runs all three, in the order
        // the host wrote them.
        assertEquals(listOf("context", "client", "process"), ran("app.tenshu.drive", hostMintsSystemSession = false))
        // Control's own in-process session; a plain test registry passes no id at all.
        assertEquals(listOf("context", "client", "process"), ran(null, hostMintsSystemSession = false))
    }

    /**
     * The one argument of a per-context call that belongs to the process: Android's calendar
     * action holder is filled from the context that runs the process part and from no other.
     */
    @Test
    fun `the calendar action holder is passed only from the context that runs the process part`() {
        val android = File(ROOT.format("android")).readText()
        assertTrue(
            "actionHandler = get<CalendarReminderActionHolder>().takeIf { parts.runsProcessPart }" in android,
            "Android's initCalendarService must receive the action holder only where parts.runsProcessPart: " +
                "the handler writes through the context that filled the holder, and an app's session ends.",
        )
        assertTrue(SessionInitParts(ClientRegistry.SYSTEM_CLIENT_ID, hostMintsSystemSession = true).runsProcessPart)
        assertTrue(!SessionInitParts("app.tenshu.drive", hostMintsSystemSession = true).runsProcessPart)
        assertTrue(SessionInitParts("app.tenshu.drive", hostMintsSystemSession = false).runsProcessPart)
    }

    /** Which hosts mint a system session is a host's choice, made in its platform module. */
    @Test
    fun `desktop and Android bind the system session on, and on iOS Control's own module does`() {
        val binding = Regex("""single\(named\(MINT_SYSTEM_SESSION\)\)\s*\{\s*(\w+)\s*}""")
        fun bound(host: String): List<String> =
            binding.findAll(structureOf(File(ROOT.format(host)).readText())).map { it.groupValues[1] }.toList()

        assertEquals(listOf("true"), bound("desktop"))
        assertEquals(
            listOf("true"),
            bound("android"),
            "Android Control mints a system session: without it the runtime and the holders the " +
                "WorkManager workers read end with whichever app's session built them.",
        )
        assertEquals(
            emptyList(),
            bound("ios"),
            "The iOS platform module must bind nothing: every route-1 app assembles it, and a route-1 " +
                "process has one session and nothing to outlive it. Control binds it in its own module.",
        )
        val controlSurface = File(IOS_CONTROL_SURFACE)
        // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
        assertTrue(controlSurface.isFile, "ControlSurface moved; this test is no longer guarding.")
        val surface = structureOf(controlSurface.readText())
        val controlOnly = surface.substringAfter("private fun controlOnlyModule(): Module = module {").substringBefore("\n    }\n")
        assertEquals(
            listOf("true"),
            binding.findAll(controlOnly).map { it.groupValues[1] }.toList(),
            "Control on iOS mints a system session, bound in the module only Control's graph assembles.",
        )
        assertEquals(
            1,
            binding.findAll(surface).count(),
            "ControlSurface binds the system session once, in controlOnlyModule().",
        )
        assertTrue(
            "listOfNotNull(buildProxyModule(), buildPlatformProxyModule(), controlOnlyModule(), devRelayOverrideModule())" in surface,
            "Control's graph must assemble controlOnlyModule() after the platform module.",
        )
        val common = File("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt").readText()
        assertTrue(
            "mintSystemSession = getOrNull<Boolean>(named(MINT_SYSTEM_SESSION)) ?: false" in common,
            "the registry must take the host's choice, defaulting to off.",
        )
    }

    /**
     * What a host that mints a system session owes inside statements the scan above names only by
     * their first line (`sync-runtime-process-owner.md` §3.8, and "As built (P2b)" for Android).
     */
    @Test
    fun `a host with a system session feeds the scheduler the apps' streams, and Android's service keeps the process's own sessions`() {
        for (host in listOf("desktop", "android")) {
            assertTrue(
                "activeStreamCount = get<ClientRegistry>().clientStreamCount" in structureOf(File(ROOT.format(host)).readText()),
                "$host: initSyncService must be passed the client sessions' stream count. The runtime is built on " +
                    "the system context, which no app streams through, so its own count never selects the fast poll interval.",
            )
        }
        // iOS: one hook for Control and every route-1 app. Control's runtime is on the system
        // context; a route-1 app's is on its one session, whose own count is the right input.
        assertTrue(
            "activeStreamCount = get<ClientRegistry>().clientStreamCount.takeIf { hostMintsSystemSession }" in
                structureOf(File(ROOT.format("ios")).readText()),
            "ios: initSyncService must be passed the client sessions' stream count where the host mints a system " +
                "session (Control), and nothing where it does not (a route-1 app).",
        )
        val service = File(PROXY_SERVICE)
        // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
        assertTrue(service.isFile, "ProxyService moved; this test is no longer guarding.")
        val onDestroy = structureOf(service.readText()).substringAfter("override fun onDestroy()").substringBefore("super.onDestroy()")
        assertTrue(
            "proxyGateway.quiesceSessionsAndJoin(processClientId = packageName)" in onDestroy,
            "ProxyService.onDestroy must name Control's own in-process session as the one to keep: the system " +
                "session's constraint gate reads preferences through it, and an in-process stream is not reopened.",
        )
        for (final in listOf("shutdownAndJoin", "shutdown()", "unregisterAll")) {
            assertTrue(final !in onDestroy, "ProxyService.onDestroy must not call $final: the process outlives the service.")
        }
    }

    /**
     * Control's graph on iOS is closed and built again at a fence (`sync-runtime-process-owner.md`
     * §5). The system session must end with the graph it was minted in: its scope hangs off the
     * graph's root job, which the close cancels, and the new graph has a registry of its own.
     */
    @Test
    fun `Control's rebuild on iOS closes the old graph before it builds the new one`() {
        val surface = structureOf(File(IOS_CONTROL_SURFACE).readText())
        val rebuild = surface.substringAfter("private fun rebuildRealRuntime() {").substringBefore("\n    }\n")
        val close = rebuild.indexOf("old?.let(::closeProxyGraph)")
        val install = rebuild.indexOf("installRealRuntime()")
        assertTrue(
            close in 0 until install,
            "rebuildRealRuntime must close the old graph (closeProxyGraph cancels its root job, and with it the " +
                "system session and the sync engine on it) before installRealRuntime builds the next.",
        )
    }

    @Test
    fun `the scan sees through comments, strings and templates`() {
        val scan = scanInitHook(
            """
            single<ExecutionContext.() -> Unit>(named("platformProxyInitialization")) {
                val init: ExecutionContext.() -> Unit = {
                    val parts = sessionInitParts()
                    val syncManager = get<SyncManager>()
                    parts.perContext {
                        // parts.perClient { notACall() }
                        println("a } brace and ${'$'}{label("x }")} in a string") /* and } here */
                        val chained =
                            first()
                                .second()
                    }
                    val components = parts.perContext {
                        initSyncService(
                            a = 1,
                        )
                    }
                    parts.perClient { answerTheUi() }
                    strayCall()
                }
                init
            }
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                "context | println(\"a } brace and \${label(\"x }\")} in a string\")",
                "context | val chained = first()",
                "context | initSyncService(",
                "client | answerTheUi()",
            ),
            scan.statements,
        )
        assertEquals(listOf("`strayCall()` is outside every part."), scan.problems)
    }

    private class Scan(val statements: List<String>, val problems: List<String>)

    private companion object {
        const val ROOT = "src/%sMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt"

        /** Android's bound service, in the app module beside this one. */
        const val PROXY_SERVICE = "../control/src/main/java/app/tenshu/control/android/server/ProxyService.kt"

        /** Control's surface on iOS, which assembles Control's graph and rebuilds it. */
        const val IOS_CONTROL_SURFACE = "../tenshu-sdk-ios-control/src/iosMain/kotlin/org/tenshu/sdk/ios/ControlSurface.kt"

        val GATE = Regex("""^(?:val \w+ = )?parts\.per(Context|Client|Process) \{(.*)$""")

        /** A bare DI lookup shared by several parts; it starts nothing. */
        val LOOKUP = Regex("""^val \w+ = get<[\w.]+>\(\)$""")

        /**
         * The hook's statements as `part | first line`, in order, and whatever breaks the shape.
         * Internal to the test, and exercised by a test of its own above.
         */
        fun scanInitHook(source: String): Scan {
            val problems = mutableListOf<String>()
            val statements = mutableListOf<String>()
            val structure = structureOf(source)
            val original = source.lines()
            val blanked = structure.lines()

            if (Regex("""\bSessionInitParts\(""").containsMatchIn(structure)) {
                problems += "builds its own SessionInitParts; a host obtains them from sessionInitParts() only."
            }
            val opening = "val init: ExecutionContext.() -> Unit = {"
            val open = structure.indexOf(opening)
            if (open < 0 || structure.indexOf(opening, open + 1) >= 0) {
                return Scan(statements, problems + "expected exactly one `$opening`; the scan is stale.")
            }
            val close = closingBrace(structure, open + opening.length - 1)
            val first = structure.substring(0, open).count { it == '\n' } + 1
            val last = structure.substring(0, close).count { it == '\n' } - 1

            /** The line as written, without its trailing comment. */
            fun text(line: Int): String = original[line].take(blanked[line].trimEnd().length).trim()

            /** A statement's name: its first line, joined with the next when it ends in `=`. */
            fun name(range: IntRange): String {
                val head = text(range.first)
                if (!head.endsWith("=")) return head
                val next = (range.first + 1..range.last).first { blanked[it].isNotBlank() }
                return head + " " + text(next)
            }

            val top = statementsIn(blanked, first..last)
            if (top.firstOrNull()?.let(::name) != "val parts = sessionInitParts()") {
                problems += "the hook must start with `val parts = sessionInitParts()`."
            }
            top.drop(1).forEach { range ->
                val head = name(range)
                val gate = GATE.matchEntire(head)
                when {
                    gate != null -> {
                        val part = gate.groupValues[1].lowercase()
                        val inner: List<IntRange>
                        if (range.first == range.last) {
                            // `parts.perX { one() }` on one line.
                            val body = gate.groupValues[2].trim()
                            if (!body.endsWith("}")) problems += "`$head` does not end where its block closes."
                            statements += "$part | " + body.removeSuffix("}").trim()
                            inner = emptyList()
                        } else {
                            if (gate.groupValues[2].isNotBlank()) problems += "`$head`: start the block's statements on the next line."
                            if (blanked[range.last].trim() != "}") {
                                problems += "`$head` does not end where its block closes; nothing may be chained onto a part."
                            }
                            inner = statementsIn(blanked, range.first + 1 until range.last)
                        }
                        inner.forEach { statements += "$part | " + name(it) }
                        (range.first + 1..range.last).forEach { line ->
                            if ("parts.per" in blanked[line] || "sessionInitParts" in blanked[line]) {
                                problems += "`${text(line)}` nests a part inside the $part part."
                            }
                        }
                    }
                    LOOKUP.matches(head) && range.first == range.last -> Unit
                    else -> problems += "`$head` is outside every part."
                }
            }
            return Scan(statements, problems)
        }

        /** The ranges of the statements at brace depth zero within [lines], blank lines skipped. */
        fun statementsIn(blanked: List<String>, lines: IntRange): List<IntRange> {
            val ranges = mutableListOf<IntRange>()
            var start = -1
            var end = -1
            var depth = 0
            var previous = ""
            for (line in lines) {
                val trimmed = blanked[line].trim()
                if (trimmed.isEmpty()) continue
                val continues = previous.endsWith("=") ||
                    trimmed.startsWith(".") || trimmed.startsWith("?.") || trimmed.startsWith("?:")
                if (depth == 0 && !continues) {
                    if (start >= 0) ranges += start..end
                    start = line
                }
                trimmed.forEach {
                    when (it) {
                        '(', '{', '[' -> depth++
                        ')', '}', ']' -> depth--
                    }
                }
                end = line
                previous = trimmed
            }
            if (start >= 0) ranges += start..end
            return ranges
        }

        /** Index of the brace that closes the one at [open]. [structure] has no braces in strings. */
        fun closingBrace(structure: String, open: Int): Int {
            var depth = 0
            for (i in open until structure.length) {
                when (structure[i]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) return i
                }
            }
            error("unbalanced braces after offset $open")
        }

        /**
         * [source] with every comment and the inside of every string and char literal replaced by
         * spaces: the same length and the same lines, so offsets carry over, and a brace that is
         * left is a brace of the code.
         */
        fun structureOf(source: String): String {
            val out = StringBuilder(source)
            var i = 0

            fun blank(from: Int, to: Int) {
                for (k in from until minOf(to, out.length)) if (out[k] != '\n') out[k] = ' '
            }

            fun end(of: Int): Int = if (of < 0) source.length else of

            lateinit var string: (String) -> Unit

            /** Scans code; inside a `${ }` template it returns at the brace that closes it. */
            fun code(inTemplate: Boolean) {
                var depth = 0
                while (i < source.length) {
                    val c = source[i]
                    when {
                        source.startsWith("//", i) -> end(source.indexOf('\n', i)).let { blank(i, it); i = it }
                        source.startsWith("/*", i) -> {
                            val to = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                            blank(i, to)
                            i = to
                        }
                        source.startsWith("\"\"\"", i) -> string("\"\"\"")
                        c == '"' -> string("\"")
                        c == '\'' -> {
                            val to = end(source.indexOf('\'', if (source.getOrNull(i + 1) == '\\') i + 3 else i + 2))
                            blank(i + 1, to)
                            i = to + 1
                        }
                        inTemplate && c == '{' -> { depth++; i++ }
                        inTemplate && c == '}' -> { if (depth == 0) return; depth--; i++ }
                        else -> i++
                    }
                }
            }

            string = { quote ->
                i += quote.length
                val start = i
                var closed = false
                while (i < source.length && !closed) {
                    when {
                        quote.length == 1 && source[i] == '\\' -> i += 2
                        source.startsWith("\${", i) -> {
                            i += 2
                            code(inTemplate = true)
                            i++
                        }
                        source.startsWith(quote, i) -> {
                            blank(start, i)
                            i += quote.length
                            closed = true
                        }
                        else -> i++
                    }
                }
            }

            code(inTemplate = false)
            return out.toString()
        }

        val DESKTOP = """
            process | get<org.tenshu.sync.proxy.SharedRealmEntitlements>().bind(this)
            context | if (ORPHANED_BYTES_SWEEP_ENABLED) {
            context | initFileService(
            process | get<org.tenshu.file.proxy.RootFolderSeed>().bind(this)
            process | sessionScope.launch { registerOfflineKeeperSchedule() }
            process | sessionScope.launch { registerThumbnailBackfillSchedule() }
            process | sessionScope.launch { registerMediaIndexSchedule() }
            process | sessionScope.launch { registerDocumentIndexSchedule() }
            context | val arrivalsContext: ExecutionContext = this
            context | val arrivals = get<org.tenshu.inference.proxy.ArrivalQueue>()
            context | installNewArrivalsIndexing(
            context | initIdentityService()
            context | initNotificationService(tombstoneEmitterHolder = emitterHolder)
            context | initTimelineService(mergerRegistry)
            context | initHealthService()
            context | initPlaceService(mergerRegistry, corroboration = VisitTimeCorroboration(this))
            context | initIngestService()
            context | initPreferenceService()
            context | initHubManagementService()
            context | initHomeDeviceService()
            context | initRoutineService()
            context | initContactService { get<FileDatabase>() }
            context | initMailService()
            process | sessionScope.launch { registerContactPhotoSweepSchedule() }
            context | initPhotoService()
            context | initCalendarService(implementationFactory, planRemindersOnStart = true)
            process | initStorageService(sessionScope, get<StorageProvider>(), get<StorageCapacityHolder>())
            context | initEntitlementStorageReading(
            process | initEntitlementStorageWriting(
            process | sessionScope.launch { registerSubscriptionRefreshSchedule() }
            context | errorEventRecorder = loggingServiceProxyImplementationFactory(
            context | initAppService()
            context | val constraintGate = ConstraintSyncGate(
            context | val pauseState = getOrNull<SyncPauseState>()
            context | val syncGate = if (pauseState != null) {
            context | val storageGate = StorageSyncGate(get<StorageCapacityHolder>(), syncManager)
            context | val realmRegistrar = RealmRegistrar(syncManager, cryptoManager, get<SyncRelay>())
            context | val grantBaseUrl: String = get(named("syncRelayUrl"))
            context | val grantHttpClient: io.ktor.client.HttpClient = get()
            context | val grantedRelayFactory: (org.tenshu.sync.common.RealmContext) -> org.tenshu.sync.common.SyncRelay? = { realmContext ->
            context | initSyncService(
            process | val invitePickup = InviteResponsePickup(this, get<ContactProxyComponents>())
            process | components.scheduler.addSyncCycleHook { invitePickup.checkOnce() }
            process | if (get<String>(named("mailServerUrl")).isNotBlank()) {
            process | orphanedFileSweeper?.let { sweeper ->
            process | get<EntitlementRecordCredentialProvider>().onRecordUsable = {
            process | components.realmRegistry.sharedRealmEntitlements = get<org.tenshu.sync.proxy.SharedRealmEntitlements>()
            process | components.scheduler.addSyncCycleHook {
            process | emitterHolder.emitter = components.tombstoneEmitter
            process | blockEmitterHolder.emitter = components.syncBlockEmitter
            process | blockEmitterHolder.fileContentEmitter = components.fileContentEmitter
            process | realmRegistryHolder.realmRegistry = components.realmRegistry
            process | syncSchedulerHolder.scheduler = components.scheduler
        """

        val ANDROID = """
            process | get<org.tenshu.sync.proxy.SharedRealmEntitlements>().bind(this)
            context | initFileService(emitterHolder, get<FileDatabase>(), get<ObjectStore>())
            process | get<org.tenshu.file.proxy.RootFolderSeed>().bind(this)
            process | sessionScope.launch { registerOfflineKeeperSchedule() }
            process | sessionScope.launch { registerThumbnailBackfillSchedule() }
            process | sessionScope.launch { registerMediaIndexSchedule() }
            process | sessionScope.launch { registerDocumentIndexSchedule() }
            context | val arrivalsContext = androidContext()
            context | installNewArrivalsIndexing(
            context | initIdentityService()
            context | initNotificationService(tombstoneEmitterHolder = emitterHolder)
            context | initTimelineService(mergerRegistry)
            context | initHealthService()
            context | initPlaceService(mergerRegistry, corroboration = VisitTimeCorroboration(this))
            context | initIngestService()
            context | initPreferenceService()
            context | initHubManagementService()
            context | initHomeDeviceService()
            context | initRoutineService()
            context | initContactService { get<FileDatabase>() }
            context | initMailService()
            process | sessionScope.launch { registerContactPhotoSweepSchedule() }
            context | initPhotoService()
            context | initCalendarService(
            process | sessionScope.launch { registerSubscriptionRefreshSchedule() }
            process | initStorageService(sessionScope, get<StorageProvider>(), get<StorageCapacityHolder>())
            context | initEntitlementStorageReading(
            process | initEntitlementStorageWriting(
            context | initAppService()
            context | errorEventRecorder = loggingServiceProxyImplementationFactory(
            context | val syncGate = ConstraintSyncGate(
            context | val storageGate = StorageSyncGate(get<StorageCapacityHolder>(), syncManager)
            context | val realmRegistrar = RealmRegistrar(syncManager, cryptoManager, get<SyncRelay>())
            context | val grantBaseUrl: String = get(named("syncRelayUrl"))
            context | val grantHttpClient: io.ktor.client.HttpClient = get()
            context | val grantedRelayFactory: (org.tenshu.sync.common.RealmContext) -> org.tenshu.sync.common.SyncRelay? = { realmContext ->
            context | initSyncService(
            process | val invitePickup = InviteResponsePickup(this, get<ContactProxyComponents>())
            process | components.scheduler.addSyncCycleHook { invitePickup.checkOnce() }
            process | if (get<String>(named("mailServerUrl")).isNotBlank()) {
            process | orphanedFileSweeper?.let { sweeper ->
            process | get<EntitlementRecordCredentialProvider>().onRecordUsable = {
            process | components.realmRegistry.sharedRealmEntitlements = get<org.tenshu.sync.proxy.SharedRealmEntitlements>()
            process | components.scheduler.addSyncCycleHook {
            process | emitterHolder.emitter = components.tombstoneEmitter
            process | blockEmitterHolder.emitter = components.syncBlockEmitter
            process | blockEmitterHolder.fileContentEmitter = components.fileContentEmitter
            process | realmRegistryHolder.realmRegistry = components.realmRegistry
            process | syncSchedulerHolder.scheduler = components.scheduler
            process | scheduledOpDispatcherHolder.install(this)
            process | get<app.tenshu.control.indexing.ManualIndexContextHolder>().executionContext = this
            process | BackgroundSyncScheduler(
            process | get<org.tenshu.sync.proxy.SyncPushScheduler>().start()
        """

        val IOS = """
            process | get<org.tenshu.sync.proxy.SharedRealmEntitlements>().bind(this)
            context | initFileService(
            process | sessionScope.launch { registerOfflineKeeperSchedule() }
            context | initIdentityService()
            context | initNotificationService(tombstoneEmitterHolder = emitterHolder)
            context | initTimelineService(mergerRegistry)
            context | initHealthService()
            context | initPlaceService(mergerRegistry, corroboration = VisitTimeCorroboration(this))
            context | initIngestService()
            context | initPreferenceService()
            context | initHubManagementService()
            context | initHomeDeviceService()
            context | initRoutineService()
            context | initContactService { get<FileDatabase>() }
            context | initMailService()
            process | sessionScope.launch { registerContactPhotoSweepSchedule() }
            context | initPhotoService()
            context | initCalendarService(implementationFactory)
            process | initStorageService(sessionScope, get<StorageProvider>(), get<StorageCapacityHolder>())
            context | initEntitlementStorageReading(
            process | initEntitlementStorageWriting(
            process | sessionScope.launch { registerSubscriptionRefreshSchedule() }
            context | errorEventRecorder = loggingServiceProxyImplementationFactory(
            context | initAppService()
            context | val syncGate = ConstraintSyncGate(
            context | val storageGate = StorageSyncGate(get<StorageCapacityHolder>(), syncManager)
            context | val realmRegistrar = RealmRegistrar(syncManager, cryptoManager, get<SyncRelay>())
            context | val grantBaseUrl: String = get(named("syncRelayUrl"))
            context | val grantHttpClient: HttpClient = get()
            context | val grantedRelayFactory: (org.tenshu.sync.common.RealmContext) -> org.tenshu.sync.common.SyncRelay? = { realmContext ->
            context | initSyncService(
            process | val invitePickup = InviteResponsePickup(this, get<ContactProxyComponents>())
            process | components.scheduler.addSyncCycleHook { invitePickup.checkOnce() }
            process | if (get<String>(named("mailServerUrl")).isNotBlank()) {
            process | orphanedFileSweeper?.let { sweeper ->
            process | get<EntitlementRecordCredentialProvider>().onRecordUsable = {
            process | components.realmRegistry.sharedRealmEntitlements = get<org.tenshu.sync.proxy.SharedRealmEntitlements>()
            process | components.scheduler.addSyncCycleHook {
            process | emitterHolder.emitter = components.tombstoneEmitter
            process | blockEmitterHolder.emitter = components.syncBlockEmitter
            process | blockEmitterHolder.fileContentEmitter = components.fileContentEmitter
            process | realmRegistryHolder.realmRegistry = components.realmRegistry
            process | syncSchedulerHolder.scheduler = components.scheduler
        """

        val HOSTS = listOf(
            Triple("desktop", ROOT.format("desktop"), DESKTOP),
            Triple("Android", ROOT.format("android"), ANDROID),
            Triple("iOS", ROOT.format("ios"), IOS),
        )
    }
}
