package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Source audit over all three `PlatformProxyModule`s: **a host's process work is one hook, run once
 * on the proxy's caller, and its session hook is the session's part in the sync engine and nothing
 * else** (`core-session-proxy-context.md` SC-D6, "As built (SC3b)").
 *
 * ⚠⚠ Neither hook is driven from a test with the hosts' real wiring, and a statement in the wrong
 * one fails silently: work in the session hook runs once per connected app, and a session that
 * does not attach seals none of its saves. So both are checked where they are visible, in source.
 *
 * The process hook's top-level statements are compared, in order, with the list below; a statement
 * is named by its first line. The order is the order the hosts wrote, which carries meaning (the
 * sync engine is built after the services whose observers it reaches, and its holders are filled
 * after it is built).
 */
class ProxyInitializationWiringTest {

    @Test
    fun `every statement of a host's process initialisation is pinned, in order`() {
        val problems = HOSTS.flatMap { (host, path, expected) ->
            val module = File(path)
            // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
            assertTrue(module.isFile, "the $host PlatformProxyModule moved; this test is no longer guarding.")
            val scan = scanHook(module.readText(), PROCESS_HOOK)
            val pinned = expected.trimIndent().lines().filter { it.isNotBlank() }
            buildList {
                scan.problems.forEach { add("$host: $it") }
                // ⚠ Anti-vacuity again: a hook the scan cannot read has no statements to compare.
                if (scan.statements.size < 30) add("$host: the scan found almost nothing in the process hook; it is stale.")
                if (scan.statements != pinned) {
                    (scan.statements - pinned.toSet()).forEach { add("$host: not in this test's list: `$it`") }
                    (pinned - scan.statements.toSet()).forEach { add("$host: in this test's list and not in the hook: `$it`") }
                    if (scan.statements.toSet() == pinned.toSet()) add("$host: the same statements, in a different order.")
                    add("$host: the hook as it stands, for the list in this test:\n" + scan.statements.joinToString("\n") { "            $it" })
                }
            }
        }

        assertTrue(
            problems.isEmpty(),
            "A host's process initialisation changed. It runs once per proxy graph, on the proxy's caller,\n" +
                "before the first session; update its list here in the order the host now runs it, in ALL\n" +
                "THREE PlatformProxyModule.kt where the change applies.\n\n" + problems.joinToString("\n"),
        )
    }

    /** What a session still owes: the recorder the caller built, and its own part in the engine. */
    @Test
    fun `a host's session hook copies the recorder and attaches to the sync engine, and does nothing else`() {
        for ((host, path, _) in HOSTS) {
            val scan = scanHook(File(path).readText(), SESSION_HOOK)
            assertEquals(emptyList(), scan.problems, host)
            assertEquals(
                listOf("errorEventRecorder = proxy.caller.errorEventRecorder", "attachToSyncEngine()"),
                scan.statements,
                "$host: the session hook runs once per connected app. Process work belongs in the " +
                    "PROXY_PROCESS_INITIALIZATION hook; a session that does not attach seals none of its saves.",
            )
        }
    }

    /** The registry runs the process hook on its caller, as its install point. */
    @Test
    fun `the registry runs the process hook on the proxy's caller, and takes the host's wait step`() {
        val source = File("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt").readText()
        val common = structureOf(source)
        val install = common.substringAfter("proxyInitialization = {").substringBefore("},")
        assertTrue("named(PROXY_PROCESS_INITIALIZATION)" in install, "the install point must look up the process hook")
        assertTrue("caller.processInitialization()" in install, "the process hook must run on the proxy's caller")
        assertTrue(
            "proxyInitWait = getOrNull<() -> Unit>(named(PROXY_INIT_WAIT))" in common,
            "the registry must take the host's wait step where one is bound",
        )
        assertTrue(
            "initialization = get<SessionContext.() -> Unit>(named(\"platformProxyInitialization\"))" in source,
            "every session must run the host's session hook",
        )
    }

    /**
     * Every host feeds the scheduler the apps' streams: the engine is built on the proxy's caller,
     * which no app streams through, so its own count never selects the fast poll interval.
     */
    @Test
    fun `every host feeds the scheduler the apps' streams`() {
        for (host in listOf("desktop", "android", "ios")) {
            val process = File(ROOT.format(host)).readText()
            val text = structureOf(process)
            assertEquals(
                1,
                Regex("""activeStreamCount = get<ClientRegistry>\(\)\.clientStreamCount\s*,""").findAll(text).count(),
                "$host: initSyncService must be passed the sessions' stream count, unconditionally.",
            )
        }
    }

    /** ⚠⚠ Without it nothing notices that another device replaced a file, and the old copy is served for good. */
    @Test
    fun `every host gives up replaced copies`() {
        for (host in listOf("desktop", "android", "ios")) {
            val call = structureOf(File(ROOT.format(host)).readText()).substringAfter("initFileService(").substringBefore("ensureRootFolder")
            assertTrue(
                Regex("""replacedCopies = org\.tenshu\.file\.proxy\.ReplacedCopiesWiring\(blockEmitterHolder\) \{ syncManager\.currentDeviceId \},""").containsMatchIn(call),
                "$host: initFileService must be passed the replaced-copies wiring.",
            )
        }
    }

    /**
     * Android's `onDestroy` keeps Control's in-process session (§13.3 of the sync track): the
     * process hook's constraint gate and background scheduler read preferences as streams through
     * it, and an in-process stream is not reopened. It never ends the proxy: the process outlives
     * the service.
     */
    @Test
    fun `Android's service teardown keeps the process's own session and the proxy`() {
        val service = File(PROXY_SERVICE)
        // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
        assertTrue(service.isFile, "ProxyService moved; this test is no longer guarding.")
        val onDestroy = structureOf(service.readText()).substringAfter("override fun onDestroy()").substringBefore("super.onDestroy()")
        assertTrue(
            "proxyGateway.quiesceSessionsAndJoin(processClientId = packageName)" in onDestroy,
            "ProxyService.onDestroy must name Control's own in-process session as the one to keep.",
        )
        for (final in listOf("shutdownAndJoin", "shutdown()", "unregisterAll")) {
            assertTrue(final !in onDestroy, "ProxyService.onDestroy must not call $final: the process outlives the service.")
        }
    }

    /**
     * On iOS both Control's graph and every route-1 graph bind a wait step: the thread inside the
     * proxy's attempt can be parked at the shared store's gate, which only the main thread reopens.
     */
    @Test
    fun `on iOS, Control and the route-1 graph bind the wait step, and no host mints a system session`() {
        val controlSurface = File(IOS_CONTROL_SURFACE)
        val routeOne = File(IOS_ROUTE_ONE)
        // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
        assertTrue(controlSurface.isFile, "ControlSurface moved; this test is no longer guarding.")
        assertTrue(routeOne.isFile, "FirstPartyLocalRuntime moved; this test is no longer guarding.")
        val step = "single<() -> Unit>(named(PROXY_INIT_WAIT)) { ControlSharedReplica::proxyInitWaitStep }"
        val surface = structureOf(controlSurface.readText())
        val controlOnly = surface.substringAfter("private fun controlOnlyModule(): Module = module {").substringBefore("\n    }\n")
        assertTrue(step in controlOnly, "Control on iOS must bind the wait step in controlOnlyModule()")
        assertTrue(step in structureOf(routeOne.readText()), "a route-1 graph must bind the wait step")
        for ((host, path, _) in HOSTS) {
            assertTrue("MINT_SYSTEM_SESSION" !in File(path).readText(), "$host still names a system session")
        }
    }

    /**
     * Control's graph on iOS is closed and built again at a fence. The engine must end with the
     * graph it was built in: it runs on the proxy's scope, which the close cancels, and the new
     * graph has a registry of its own.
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
                "proxy's scope and the sync engine on it) before installRealRuntime builds the next.",
        )
    }

    @Test
    fun `the scan sees through comments, strings and templates`() {
        val scan = scanHook(
            """
            single<SessionContext.() -> Unit>(named(PROXY_PROCESS_INITIALIZATION)) {
                val init: SessionContext.() -> Unit = {
                    // notACall()
                    println("a } brace and ${'$'}{label("x }")} in a string") /* and } here */
                    val chained =
                        first()
                            .second()
                    initSyncService(
                        a = 1,
                    )
                }
                init
            }
            """.trimIndent(),
            PROCESS_HOOK,
        )

        assertEquals(
            listOf(
                "println(\"a } brace and \${label(\"x }\")} in a string\")",
                "val chained = first()",
                "initSyncService(",
            ),
            scan.statements,
        )
        assertEquals(emptyList(), scan.problems)
    }

    private class Scan(val statements: List<String>, val problems: List<String>)

    private companion object {
        const val ROOT = "src/%sMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt"

        /** Android's bound service, in the app module beside this one. */
        const val PROXY_SERVICE = "../control/src/main/java/app/tenshu/control/android/server/ProxyService.kt"

        /** Control's surface on iOS, which assembles Control's graph and rebuilds it. */
        const val IOS_CONTROL_SURFACE = "../../../ios/tenshu-sdk-ios-control/src/iosMain/kotlin/org/tenshu/sdk/ios/ControlSurface.kt"

        /** The route-1 graph every first-party iOS app but Control assembles. */
        const val IOS_ROUTE_ONE = "../../../ios/tenshu-sdk-ios-core/src/iosMain/kotlin/org/tenshu/sdk/ios/FirstPartyLocalRuntime.kt"

        const val PROCESS_HOOK = "single<SessionContext.() -> Unit>(named(PROXY_PROCESS_INITIALIZATION)) {"
        const val SESSION_HOOK = "single<SessionContext.() -> Unit>(named(\"platformProxyInitialization\")) {"

        /** The top-level statements of the hook bound under [binding], by first line, in order. */
        fun scanHook(source: String, binding: String): Scan {
            val problems = mutableListOf<String>()
            val structure = structureOf(source)
            val original = source.lines()
            val blanked = structure.lines()
            // The binding's name sits in a string, so it is found in the source, at the same offset.
            val at = source.indexOf(binding)
            if (at < 0 || source.indexOf(binding, at + 1) >= 0) {
                return Scan(emptyList(), listOf("expected exactly one `$binding`; the scan is stale."))
            }
            val opening = "val init: SessionContext.() -> Unit = {"
            val open = structure.indexOf(opening, at)
            if (open < 0) return Scan(emptyList(), listOf("no `$opening` after `$binding`; the scan is stale."))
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

            return Scan(statementsIn(blanked, first..last).map(::name), problems)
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
            sessionScope.launch {
            get<org.tenshu.sync.proxy.SharedRealmEntitlements>().bind(this)
            val syncManager = get<SyncManager>()
            val cryptoManager = get<SyncCryptoManager>()
            val mergerRegistry = get<SemanticMergerRegistry>()
            val emitterHolder = get<org.tenshu.sync.common.TombstoneEmitterHolder>()
            val blockEmitterHolder = get<org.tenshu.sync.common.SyncBlockEmitterHolder>()
            val processorHolder = get<org.tenshu.sync.proxy.SyncProcessorHolder>()
            val realmRegistryHolder = get<org.tenshu.sync.proxy.RealmRegistryHolder>()
            val syncSchedulerHolder = get<org.tenshu.sync.proxy.SyncSchedulerHolder>()
            val orphanedBytesSweep = if (ORPHANED_BYTES_SWEEP_ENABLED) {
            val orphanedFileSweeper = initFileService(
            get<org.tenshu.file.proxy.RootFolderSeed>().bind(this)
            sessionScope.launch { registerOfflineKeeperSchedule() }
            sessionScope.launch { registerThumbnailBackfillSchedule() }
            sessionScope.launch { registerLargePreviewBackfillSchedule() }
            sessionScope.launch { registerMediaIndexSchedule() }
            sessionScope.launch { registerDocumentIndexSchedule() }
            val arrivals = get<org.tenshu.inference.proxy.ArrivalQueue>()
            installNewArrivalsIndexing {
            initIdentityService()
            initNotificationService(tombstoneEmitterHolder = emitterHolder)
            initTimelineService(mergerRegistry)
            initHealthService()
            initPlaceService(mergerRegistry, corroboration = VisitTimeCorroboration(this))
            initIngestService()
            initPreferenceService()
            initHubManagementService()
            initHomeDeviceService()
            initRoutineService()
            startRoutineClock(
            initContactService { get<FileDatabase>() }
            initMailService { get<FileDatabase>() }
            sessionScope.launch { registerContactPhotoSweepSchedule() }
            initPhotoService()
            initCalendarService(implementationFactory, planRemindersOnStart = true)
            initStorageService(sessionScope, get<StorageProvider>(), get<StorageCapacityHolder>())
            val publisherClient = get<PublisherClient>()
            initEntitlementStorageReading(
            initEntitlementStorageWriting(
            sessionScope.launch { registerSubscriptionRefreshSchedule() }
            errorEventRecorder = loggingServiceProxyImplementationFactory(
            initAppService()
            val constraintGate = ConstraintSyncGate(
            val pauseState = getOrNull<SyncPauseState>()
            val syncGate = if (pauseState != null) {
            val storageGate = StorageSyncGate(get<StorageCapacityHolder>(), syncManager)
            val realmRegistrar = RealmRegistrar(syncManager, cryptoManager, get<SyncRelay>())
            val grantBaseUrl: String = get(named("syncRelayUrl"))
            val grantHttpClient: io.ktor.client.HttpClient = get()
            val grantedRelayFactory: (org.tenshu.sync.common.RealmContext) -> org.tenshu.sync.common.SyncRelay? = { realmContext ->
            val components = initSyncService(
            val invitePickup = InviteResponsePickup(this, get<ContactProxyComponents>())
            components.scheduler.addSyncCycleHook { invitePickup.checkOnce() }
            if (get<String>(named("mailServerUrl")).isNotBlank()) {
            val accountTick = MailAccountTick(
            components.scheduler.addSyncCycleHook { accountTick.onSyncCycle() }
            orphanedFileSweeper?.let { sweeper ->
            get<EntitlementRecordCredentialProvider>().onRecordUsable = {
            components.realmRegistry.sharedRealmEntitlements = get<org.tenshu.sync.proxy.SharedRealmEntitlements>()
            components.scheduler.addSyncCycleHook {
            emitterHolder.emitter = components.tombstoneEmitter
            blockEmitterHolder.emitter = components.syncBlockEmitter
            blockEmitterHolder.fileContentEmitter = components.fileContentEmitter
            realmRegistryHolder.realmRegistry = components.realmRegistry
            syncSchedulerHolder.scheduler = components.scheduler
        """

        val ANDROID = """
            get<org.tenshu.sync.proxy.SharedRealmEntitlements>().bind(this)
            val syncManager = get<SyncManager>()
            val cryptoManager = get<SyncCryptoManager>()
            val mergerRegistry = get<SemanticMergerRegistry>()
            val emitterHolder = get<org.tenshu.sync.common.TombstoneEmitterHolder>()
            val blockEmitterHolder = get<org.tenshu.sync.common.SyncBlockEmitterHolder>()
            val processorHolder = get<org.tenshu.sync.proxy.SyncProcessorHolder>()
            val realmRegistryHolder = get<org.tenshu.sync.proxy.RealmRegistryHolder>()
            val syncSchedulerHolder = get<org.tenshu.sync.proxy.SyncSchedulerHolder>()
            val scheduledOpDispatcherHolder = get<org.tenshu.sync.proxy.ScheduledOpDispatcherHolder>()
            val orphanedFileSweeper = initFileService(
            get<org.tenshu.file.proxy.RootFolderSeed>().bind(this)
            sessionScope.launch { registerOfflineKeeperSchedule() }
            sessionScope.launch { registerThumbnailBackfillSchedule() }
            sessionScope.launch { registerLargePreviewBackfillSchedule() }
            sessionScope.launch { registerMediaIndexSchedule() }
            sessionScope.launch { registerDocumentIndexSchedule() }
            val arrivalsContext = androidContext()
            installNewArrivalsIndexing {
            initIdentityService()
            initNotificationService(tombstoneEmitterHolder = emitterHolder)
            initTimelineService(mergerRegistry)
            initHealthService()
            initPlaceService(mergerRegistry, corroboration = VisitTimeCorroboration(this))
            initIngestService()
            initPreferenceService()
            initHubManagementService()
            initHomeDeviceService()
            initRoutineService()
            startRoutineClock(
            initContactService { get<FileDatabase>() }
            initMailService { get<FileDatabase>() }
            sessionScope.launch { registerContactPhotoSweepSchedule() }
            initPhotoService()
            initCalendarService(
            sessionScope.launch { registerSubscriptionRefreshSchedule() }
            initStorageService(sessionScope, get<StorageProvider>(), get<StorageCapacityHolder>())
            val publisherClient = get<PublisherClient>()
            initEntitlementStorageReading(
            initEntitlementStorageWriting(
            initAppService()
            errorEventRecorder = loggingServiceProxyImplementationFactory(
            val syncGate = ConstraintSyncGate(
            val storageGate = StorageSyncGate(get<StorageCapacityHolder>(), syncManager)
            val realmRegistrar = RealmRegistrar(syncManager, cryptoManager, get<SyncRelay>())
            val grantBaseUrl: String = get(named("syncRelayUrl"))
            val grantHttpClient: io.ktor.client.HttpClient = get()
            val grantedRelayFactory: (org.tenshu.sync.common.RealmContext) -> org.tenshu.sync.common.SyncRelay? = { realmContext ->
            val components = initSyncService(
            val invitePickup = InviteResponsePickup(this, get<ContactProxyComponents>())
            components.scheduler.addSyncCycleHook { invitePickup.checkOnce() }
            if (get<String>(named("mailServerUrl")).isNotBlank()) {
            orphanedFileSweeper?.let { sweeper ->
            get<EntitlementRecordCredentialProvider>().onRecordUsable = {
            components.realmRegistry.sharedRealmEntitlements = get<org.tenshu.sync.proxy.SharedRealmEntitlements>()
            components.scheduler.addSyncCycleHook {
            emitterHolder.emitter = components.tombstoneEmitter
            blockEmitterHolder.emitter = components.syncBlockEmitter
            blockEmitterHolder.fileContentEmitter = components.fileContentEmitter
            realmRegistryHolder.realmRegistry = components.realmRegistry
            syncSchedulerHolder.scheduler = components.scheduler
            scheduledOpDispatcherHolder.install(this)
            get<app.tenshu.control.indexing.ManualIndexContextHolder>().sessionContext = this
            sessionScope.launch {
            BackgroundSyncScheduler(
            get<org.tenshu.sync.proxy.SyncPushScheduler>().start()
        """

        val IOS = """
            get<org.tenshu.sync.proxy.SharedRealmEntitlements>().bind(this)
            val syncManager = get<SyncManager>()
            val cryptoManager = get<SyncCryptoManager>()
            val mergerRegistry = get<SemanticMergerRegistry>()
            val emitterHolder = get<org.tenshu.sync.common.TombstoneEmitterHolder>()
            val blockEmitterHolder = get<org.tenshu.sync.common.SyncBlockEmitterHolder>()
            val processorHolder = get<org.tenshu.sync.proxy.SyncProcessorHolder>()
            val realmRegistryHolder = get<org.tenshu.sync.proxy.RealmRegistryHolder>()
            val syncSchedulerHolder = get<org.tenshu.sync.proxy.SyncSchedulerHolder>()
            val orphanedFileSweeper = initFileService(
            sessionScope.launch { registerOfflineKeeperSchedule() }
            initIdentityService()
            initNotificationService(tombstoneEmitterHolder = emitterHolder)
            initTimelineService(mergerRegistry)
            initHealthService()
            initPlaceService(mergerRegistry, corroboration = VisitTimeCorroboration(this))
            initIngestService()
            initPreferenceService()
            initHubManagementService()
            initHomeDeviceService()
            initRoutineService()
            initContactService { get<FileDatabase>() }
            initMailService { get<FileDatabase>() }
            sessionScope.launch { registerContactPhotoSweepSchedule() }
            initPhotoService()
            initCalendarService(implementationFactory)
            initStorageService(sessionScope, get<StorageProvider>(), get<StorageCapacityHolder>())
            val publisherClient = get<PublisherClient>()
            initEntitlementStorageReading(
            initEntitlementStorageWriting(
            sessionScope.launch { registerSubscriptionRefreshSchedule() }
            errorEventRecorder = loggingServiceProxyImplementationFactory(
            initAppService()
            val syncGate = ConstraintSyncGate(
            val storageGate = StorageSyncGate(get<StorageCapacityHolder>(), syncManager)
            val realmRegistrar = RealmRegistrar(syncManager, cryptoManager, get<SyncRelay>())
            val grantBaseUrl: String = get(named("syncRelayUrl"))
            val grantHttpClient: HttpClient = get()
            val grantedRelayFactory: (org.tenshu.sync.common.RealmContext) -> org.tenshu.sync.common.SyncRelay? = { realmContext ->
            val components = initSyncService(
            val invitePickup = InviteResponsePickup(this, get<ContactProxyComponents>())
            components.scheduler.addSyncCycleHook { invitePickup.checkOnce() }
            if (get<String>(named("mailServerUrl")).isNotBlank()) {
            orphanedFileSweeper?.let { sweeper ->
            get<EntitlementRecordCredentialProvider>().onRecordUsable = {
            components.realmRegistry.sharedRealmEntitlements = get<org.tenshu.sync.proxy.SharedRealmEntitlements>()
            components.scheduler.addSyncCycleHook {
            emitterHolder.emitter = components.tombstoneEmitter
            blockEmitterHolder.emitter = components.syncBlockEmitter
            blockEmitterHolder.fileContentEmitter = components.fileContentEmitter
            realmRegistryHolder.realmRegistry = components.realmRegistry
            syncSchedulerHolder.scheduler = components.scheduler
        """

        val HOSTS = listOf(
            Triple("desktop", ROOT.format("desktop"), DESKTOP),
            Triple("Android", ROOT.format("android"), ANDROID),
            Triple("iOS", ROOT.format("ios"), IOS),
        )
    }
}
