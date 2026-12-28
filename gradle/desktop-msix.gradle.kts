import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

// ── MSIX packaging for the Windows desktop apps ───────────────────────────────
//
// `docs/proposals/desktop-windows-port.md` §5.2 (D1: the Microsoft Store is the first channel).
// Applied from a `*-desktop` module AFTER it sets, in `extra`:
//
//     extra["tenshu.msix.identityName"] = "Tenshu.Drive"     // Identity/@Name — the peer gate's package name
//     extra["tenshu.msix.displayName"]  = "Tenshu Drive"
//     extra["tenshu.msix.appId"]        = "Drive"            // Application/@Id
//     extra["tenshu.msix.executable"]   = "TenshuDrive"      // nativeDistributions.packageName
//     extra["tenshu.msix.version"]      = "1.0.1"            // the suite version (3 parts; a 4th is added)
//     apply(from = rootProject.file("gradle/desktop-msix.gradle.kts"))
//
// `packageMsix` lays the jpackage app-image out as an MSIX (AppxManifest.xml + assets), packs it with
// `makeappx` and, when a certificate is configured, signs it with `signtool`. Windows hosts only.
//
// Three modes, one manifest:
//  - SIDE-LOAD (default): the W2 peer-gate test and the W3 toast/reminder test need a process with package
//    identity, which a `:run` never has. Signed with a local test certificate.
//  - STORE (`-Ptenshu.msix.store=true`, docs/how-to/windows-store-submission.md): the upload for Partner Center.
//    UNSIGNED (the Store re-signs), Publisher + PublisherDisplayName from Partner Center, a Store-valid version,
//    and it refuses to build unless Control and Drive are compiled to trust exactly that publisher (below).
//  - DIRECT (`-Ptenshu.msix.direct=true`, docs/how-to/windows-release.md): the tenshu.app download
//    (desktop-windows-port.md §5.1, D6). Signed from the Windows certificate store by THUMBPRINT (the release key is
//    non-exportable, so there is no .pfx to point at) and timestamped; the same exact-publisher rule as the Store.
//
// Extra module settings (both modes):
//     extra["tenshu.msix.identityPins"] = listOf("<root-relative .kt>", …)  // files that must spell the identity name
//     extra["tenshu.msix.identityReserved"] = false   // true once the name is Partner Center's reserved one
// ⚠⚠ The identity name is not ours to choose on the Store: Partner Center assigns it at the name reservation
// (Product identity → Package/Identity/Name). The peer gate pins it in Kotlin, so every pin file must name it
// literally — checked here, in both modes, because a mismatch fails closed (the package is never admitted).
//
// Logos: `<module>/icons/windows/msix/`, committed, from scripts/windows-app-icons.py (ADR 0026 §6b). Packed with a
// `resources.pri` so Windows picks the right size per place and DPI. ⚠ No fallback: a module without them fails
// here rather than shipping without logos.
//
// Inputs, each `-P<name>` → `$ENV`:
//  - tenshu.msix.publisher / TENSHU_MSIX_PUBLISHER — the manifest Publisher, which MUST equal the signing
//    certificate's subject. Default `CN=Tenshu Local Test`, the subject `scripts/windows/msix-test-cert.ps1` mints.
//  - tenshu.windowsSdkBin / TENSHU_WINDOWS_SDK_BIN — a directory holding makeappx.exe and signtool.exe.
//    Otherwise the newest `Windows Kits\10\bin\<ver>\x64`, then the NuGet `microsoft.windows.sdk.buildtools`.
//  - tenshu.msix.certPfx / TENSHU_MSIX_CERT_PFX (+ tenshu.msix.certPassword / TENSHU_MSIX_CERT_PASSWORD) —
//    default `%USERPROFILE%\.tenshu-dev\msix-test.pfx` if it exists. No certificate ⇒ an unsigned .msix,
//    which Windows will not install; the task says so.
//
// The task prints the package's PUBLISHER ID — the value Control's peer gate pins. Pass it to Control's
// build as `-Ptenshu.windowsPublisherIds=<id>` so the side-loaded Control admits the side-loaded apps.
//
// Store-mode inputs (each `-P<name>` → `$ENV`), all required:
//  - tenshu.msix.store / TENSHU_MSIX_STORE = true.
//  - tenshu.msix.publisher / TENSHU_MSIX_PUBLISHER — Partner Center's Package/Identity/Publisher (`CN=<GUID>`).
//    The local test publisher is refused.
//  - tenshu.msix.publisherDisplayName / TENSHU_MSIX_PUBLISHER_DISPLAY_NAME — Package/Properties/PublisherDisplayName.
//  - tenshu.windowsPublisherIds / TENSHU_WINDOWS_PUBLISHER_IDS — must be EXACTLY this publisher's id (so never the
//    local test publisher's, nor a stray or malformed one). ⚠⚠ Checked at configuration time, before anything compiles: Control's
//    anchor (`PeerTrustAnchor`) and every app's (`ClientPeerTrust`, :ui-core) are compiled from this same property
//    in this same build, so a Store Control without the Store id would refuse the Store-installed Drive — and
//    Drive would refuse Control. One publisher for both apps follows: one Partner Center account, one `CN=<GUID>`.
//  - Optional: tenshu.msix.storeDryRun / TENSHU_MSIX_STORE_DRY_RUN = true builds while the identity is still
//    provisional (`identityReserved = false`), for checking the package; the file is named `-DRYRUN` and must
//    never be uploaded.
//
// Direct-mode inputs (each `-P<name>` → `$ENV`):
//  - tenshu.msix.direct / TENSHU_MSIX_DIRECT = true. Never together with tenshu.msix.store.
//  - tenshu.msix.publisher / TENSHU_MSIX_PUBLISHER — the release certificate's subject (`CN=Tenshu Beta` from
//    scripts/windows/msix-release-cert.ps1). Required; the local test publisher is refused.
//  - tenshu.msix.certThumbprint / TENSHU_MSIX_CERT_THUMBPRINT — the release certificate in Cert:\CurrentUser\My.
//  - tenshu.windowsPublisherIds — EXACTLY this publisher's id, as in Store mode and for the same reason.
//  - Optional: tenshu.msix.timestampUrl / TENSHU_MSIX_TIMESTAMP_URL (RFC 3161; default DigiCert's). ⚠ Without a
//    timestamp the signature dies with the certificate, and an installed package with it.
// Direct output: build/msix/direct/<executable>_<version>_x64.msix.
// Store output: build/msix/store/<executable>_<version>_x64.msix — a plain .msix, not .msixupload: an
// .msixupload only adds an .appxsym (native PDB symbols for crash analytics), which a JVM app has none of, and
// Partner Center accepts .msix (Microsoft Learn, "App package requirements for MSIX app", checked 2026-11-10).
//
// ⚠ Configuration cache: every value `doLast` touches is declared inside the `register` block (the rule
// gradle/desktop-app-signing.gradle.kts documents).
//
// Optional: extra["tenshu.msix.fileTypes"] = listOf("ics|text/calendar|iCalendar file") declares file type
// associations (`windows.fileTypeAssociation`), one "<extension>|<MIME type>|<display name>" per entry. Windows then
// offers the app under Open with and starts it with the file's path as the first argument, the route
// `IcsDocumentOpens` reads. Mirror of jpackage's `fileAssociation(...)`, which an MSIX does not carry over.
//
// Optional, Control only: extra["tenshu.msix.trayAgentProject"] = <path to TrayAgent.csproj> publishes the
// native tray agent (desktop-windows-port.md §3.9, D5) with `dotnet publish` and ships it inside the package as
// `tray-agent\`, where Control looks for it (`WindowsTrayAgent`). `dotnet`: -Ptenshu.dotnet / TENSHU_DOTNET,
// else `C:\Program Files\dotnet\dotnet.exe`, else `dotnet` on PATH.

val trayAgentProject = (project.extra.properties["tenshu.msix.trayAgentProject"] as String?)?.let { project.file(it) }
val publishTrayAgent = trayAgentProject?.let { csproj ->
    tasks.register<Exec>("publishTrayAgent") {
        group = "windows"
        description = "Publishes the native Windows tray agent (dotnet publish) for packageMsix."
        val isWindowsHost = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
        onlyIf { isWindowsHost }
        val outDir = layout.buildDirectory.dir("tray-agent").get().asFile
        val dotnet = ((project.findProperty("tenshu.dotnet") as String?) ?: System.getenv("TENSHU_DOTNET"))
            ?: File("C:/Program Files/dotnet/dotnet.exe").takeIf { it.isFile }?.path
            ?: "dotnet"
        inputs.files(fileTree(csproj.parentFile) { include("**/*.cs", "**/*.csproj", "**/*.manifest"); exclude("bin/**", "obj/**") })
        // The cat comes from the Android vector the project embeds; a redrawn mark must republish.
        inputs.file(project.rootProject.file("apps/control/control/src/main/res/drawable/ic_launcher_monochrome.xml"))
        outputs.dir(outDir)
        // ⚠ From empty: `dotnet publish -o` adds to the folder, and packageMsix ships the whole folder, so a DLL a
        // previous publish left behind would go into the package.
        doFirst { outDir.deleteRecursively() }
        commandLine(dotnet, "publish", csproj.path, "-c", "Release", "-o", outDir.path, "-nologo", "-v", "quiet")
    }
}

tasks.register("packageMsix") {
    group = "windows"
    description = "Packages this app's jpackage app-image as a (side-loadable) MSIX — Windows hosts only."
    dependsOn("createDistributable")
    publishTrayAgent?.let { dependsOn(it) }
    val trayAgentDir = publishTrayAgent?.let { layout.buildDirectory.dir("tray-agent").get().asFile }
    trayAgentDir?.let { inputs.dir(it).optional() }
    // The agent is framework-dependent on the Windows App SDK, so the package must declare the runtime
    // ("Name|MinVersion", from the module; it must match the SDK version the csproj pins).
    val windowsAppRuntime = (project.extra.properties["tenshu.msix.windowsAppRuntime"] as String?)
        ?.takeIf { trayAgentDir != null }?.split("|")
    inputs.property("windowsAppRuntime", windowsAppRuntime?.joinToString("|").orEmpty())

    val isWindowsHost = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    onlyIf { isWindowsHost }

    fun setting(property: String, env: String): String? =
        (project.findProperty(property) as String?)?.takeIf { it.isNotBlank() }
            ?: System.getenv(env)?.takeIf { it.isNotBlank() }

    // The derivation Windows uses for a package family name's publisher half. Self-checked against Microsoft's own
    // publisher before use, so it cannot silently drift from `MsixPublisherId` (:windows-helpers, pinned by
    // MsixPublisherIdTest) — the two must agree. Run at configuration time; doLast sees only the resulting strings.
    fun publisherIdOf(value: String): String {
        val alphabet = "0123456789abcdefghjkmnpqrstvwxyz"
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_16LE))
        var bits = 0L
        for (i in 0 until 8) bits = (bits shl 8) or (digest[i].toLong() and 0xFF)
        return (0 until 13).joinToString("") { group ->
            val shift = 59 - 5 * group
            val v = if (shift >= 0) (bits ushr shift) and 0x1F else (bits shl -shift) and 0x1F
            alphabet[v.toInt()].toString()
        }
    }
    check(publisherIdOf("CN=Microsoft Corporation, O=Microsoft Corporation, L=Redmond, S=Washington, C=US") == "8wekyb3d8bbwe") {
        "publisher-id derivation is broken — it no longer reproduces Microsoft's known id"
    }

    val localTestPublisher = "CN=Tenshu Local Test"
    // The same alphabet `WindowsPeerDecision` accepts; a malformed id compiles fine and then attests nothing.
    val publisherIdPattern = Regex("^[0-9a-hjkmnp-tv-z]{13}$")
    val store = setting("tenshu.msix.store", "TENSHU_MSIX_STORE").toBoolean()
    val storeDryRun = store && setting("tenshu.msix.storeDryRun", "TENSHU_MSIX_STORE_DRY_RUN").toBoolean()
    val direct = setting("tenshu.msix.direct", "TENSHU_MSIX_DIRECT").toBoolean()
    check(!(store && direct)) { "tenshu.msix.store and tenshu.msix.direct are two different packages — pick one" }
    val certThumbprint = if (direct) setting("tenshu.msix.certThumbprint", "TENSHU_MSIX_CERT_THUMBPRINT")?.replace(" ", "")?.uppercase() else null
    val timestampUrl = setting("tenshu.msix.timestampUrl", "TENSHU_MSIX_TIMESTAMP_URL") ?: "http://timestamp.digicert.com"
    val identityName = project.extra["tenshu.msix.identityName"] as String
    val identityReserved = project.extra.properties["tenshu.msix.identityReserved"] as Boolean? ?: false
    val identityPins = (project.extra.properties["tenshu.msix.identityPins"] as List<*>?).orEmpty()
        .map { project.rootProject.file(it as String) }
    val displayName = project.extra["tenshu.msix.displayName"] as String
    // "<extension>|<MIME type>|<display name>", see the header.
    val fileTypes = (project.extra.properties["tenshu.msix.fileTypes"] as List<*>?).orEmpty().map { entry ->
        val parts = (entry as String).split("|").map { it.trim() }
        check(parts.size == 3 && Regex("^[a-z0-9]{1,16}$").matches(parts[0]) && parts[1].contains('/') && parts[2].isNotEmpty()) {
            "tenshu.msix.fileTypes entry '$entry' is not '<lowercase extension>|<MIME type>|<display name>'"
        }
        parts
    }
    inputs.property("fileTypes", fileTypes.joinToString(";") { it.joinToString("|") })
    val appId = project.extra["tenshu.msix.appId"] as String
    val executable = project.extra["tenshu.msix.executable"] as String
    val version = (project.extra["tenshu.msix.version"] as String).let { if (it.count { c -> c == '.' } == 2) "$it.0" else it }
    val publisher = setting("tenshu.msix.publisher", "TENSHU_MSIX_PUBLISHER") ?: if (store || direct) "" else localTestPublisher
    val publisherDisplayName = if (store) setting("tenshu.msix.publisherDisplayName", "TENSHU_MSIX_PUBLISHER_DISPLAY_NAME").orEmpty() else "Tenshu"
    val publisherId = publisherIdOf(publisher)
    // The ids Control's and every app's peer gate are compiled with in THIS build (control-desktop's
    // generatePeerTrustAnchor and ui-core's generateClientPeerTrust read the same property).
    val compiledPublisherIds = ((project.findProperty("tenshu.windowsPublisherIds") as String?) ?: System.getenv("TENSHU_WINDOWS_PUBLISHER_IDS"))
        ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    if (store || direct) {
        // ⚠⚠ Fail here, at configuration time, so a wrong release build stops before the long compile — not after.
        // Runs whenever this task is configured with -Ptenshu.msix.store=true or -Ptenshu.msix.direct=true (also by
        // `tasks --all` or an IDE sync).
        val mode = if (store) "Store" else "Direct"
        val problems = buildList {
            if (store) {
                if (publisher.isBlank()) add("-Ptenshu.msix.publisher is required: Partner Center → Product identity → Package/Identity/Publisher (CN=<GUID>)")
                if (publisherDisplayName.isBlank()) add("-Ptenshu.msix.publisherDisplayName is required: Partner Center → Product identity → Package/Properties/PublisherDisplayName")
                if (!identityReserved && !storeDryRun) add(
                    "the identity name '$identityName' is provisional. Replace it with Partner Center's reserved Package/Identity/Name " +
                        "in this module and in ${identityPins.joinToString { it.relativeTo(project.rootDir).path }}, then set " +
                        "extra[\"tenshu.msix.identityReserved\"] = true — or pass -Ptenshu.msix.storeDryRun=true to build a package that must never be uploaded",
                )
            } else {
                if (publisher.isBlank()) add("-Ptenshu.msix.publisher is required: the release certificate's subject (scripts/windows/msix-release-cert.ps1 prints it)")
                if (certThumbprint == null) add("-Ptenshu.msix.certThumbprint is required: the release certificate in Cert:\\CurrentUser\\My (scripts/windows/msix-release-cert.ps1 prints it)")
                else if (!Regex("^[0-9A-F]{40}$").matches(certThumbprint)) add("tenshu.msix.certThumbprint '$certThumbprint' is not a certificate thumbprint (40 hex digits)")
                if (!timestampUrl.startsWith("http")) add("tenshu.msix.timestampUrl '$timestampUrl' is not an RFC 3161 timestamp URL")
            }
            if (publisher.isNotBlank() && !publisher.startsWith("CN=")) add("tenshu.msix.publisher '$publisher' is not a publisher (it starts with CN=) — is it the PublisherDisplayName?")
            if (publisher == localTestPublisher) add("tenshu.msix.publisher is the LOCAL TEST publisher; a release needs its own")
            // ⚠⚠ Exactly the release publisher, nothing else: every id in the set may vouch for Control and Drive.
            val testId = publisherIdOf(localTestPublisher)
            val malformed = compiledPublisherIds.filterNot { publisherIdPattern.matches(it) }
            if (malformed.isNotEmpty()) add(
                "tenshu.windowsPublisherIds holds ${malformed.joinToString()} — not a publisher id (13 characters of " +
                    "0-9a-hjkmnp-tv-z, the half of a package family name after the '_')",
            )
            if (testId in compiledPublisherIds) add(
                "tenshu.windowsPublisherIds contains the LOCAL TEST publisher id $testId — anyone can mint that certificate; never ship it",
            )
            if (publisher.isNotBlank() && compiledPublisherIds != setOf(publisherId)) add(
                "the peer gates must be compiled with exactly this publisher's id, or the installed Control and Drive refuse " +
                    "each other (or trust a publisher that is not ours): pass -Ptenshu.windowsPublisherIds=$publisherId " +
                    "(currently: ${compiledPublisherIds.ifEmpty { setOf("<empty>") }.joinToString(",")})",
            )
            // The Store's rule; the direct package keeps it so one suite version means one package version everywhere.
            val parts = version.split(".").map { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it == null || it !in 0..65535 } || parts[0] == 0 || parts[3] != 0) add(
                "version $version is not a release version: four parts, each 0..65535, the first not 0 and the last 0 (the Store reserves it)",
            )
        }
        check(problems.isEmpty()) { "$mode MSIX for ${project.path} refused:\n - " + problems.joinToString("\n - ") }
    }

    val sdkBinOverride = setting("tenshu.windowsSdkBin", "TENSHU_WINDOWS_SDK_BIN")
    val userHome = System.getProperty("user.home")
    // Store uploads are never signed by us: the Store replaces any signature, and a test signature only confuses.
    // A direct release signs by thumbprint from the certificate store, never from a file.
    val certPfx = if (store || direct) null else setting("tenshu.msix.certPfx", "TENSHU_MSIX_CERT_PFX")
        ?: File(userHome, ".tenshu-dev/msix-test.pfx").takeIf { it.isFile }?.absolutePath
    // The default matches scripts/windows/msix-test-cert.ps1 — a throwaway local cert, not a secret.
    val certPassword = setting("tenshu.msix.certPassword", "TENSHU_MSIX_CERT_PASSWORD") ?: "tenshu-local-test"
    val appImage = layout.buildDirectory.dir("compose/binaries/main/app/$executable").get().asFile
    val layoutDir = layout.buildDirectory.dir("msix/layout").get().asFile
    val msixFile = when {
        storeDryRun -> layout.buildDirectory.file("msix/store/${executable}_${version}_x64-DRYRUN.msix")
        store -> layout.buildDirectory.file("msix/store/${executable}_${version}_x64.msix")
        direct -> layout.buildDirectory.file("msix/direct/${executable}_${version}_x64.msix")
        else -> layout.buildDirectory.file("msix/$executable.msix")
    }.get().asFile
    val msixLogos = project.file("icons/windows/msix")
    val priDir = layout.buildDirectory.dir("msix/pri").get().asFile
    inputs.dir(msixLogos).optional()
    // `files`, not `file`: a missing pin must reach the check below, which says what the file is for.
    inputs.files(identityPins)
    val pinNames = identityPins.map { it.path }

    inputs.property("identity", "$identityName|$publisher|$publisherDisplayName|$version|$appId|$displayName|store=$store|direct=$direct")
    inputs.property("certThumbprint", certThumbprint.orEmpty())
    inputs.property("timestampUrl", if (direct) timestampUrl else "")
    // ⚠⚠ The app-image is an input too. Without it Gradle calls this task UP-TO-DATE after a code change and
    // keeps the old package, so the installed binaries are not the source being debugged.
    inputs.dir(appImage).optional()
    inputs.property("certPfx", certPfx.orEmpty())
    outputs.file(msixFile)

    doLast {
        // The peer gate admits a package by `<identity name>_<publisher id>`, and the identity name half is
        // spelled in Kotlin. A package whose name no pin file spells is never admitted — fail closed, but loudly.
        // ⚠ Presence only: the quoted name anywhere in the file passes, so a stale constant beside a mention of
        // the new name in a comment is not caught.
        val unpinned = pinNames.map(::File).filter { !it.isFile || "\"$identityName\"" !in it.readText() }
        check(unpinned.isEmpty()) {
            "the MSIX identity name \"$identityName\" is not spelled in ${unpinned.joinToString()} — the peer gate would " +
                "never admit this package. Change the module's tenshu.msix.identityName and the pins together."
        }

        val exe = File(appImage, "$executable.exe")
        check(exe.isFile) { "no app-image launcher at $exe — did createDistributable run for this OS?" }

        // The live map's natives leave their jars for the package's own folder (`desktop-basemap-renderer.md` §11),
        // as on Linux (`scripts/linux_stage_natives.py`) and macOS (`embedMasNativeLibraries`). Left in a jar, the
        // engine's loader would extract its DLLs into %LOCALAPPDATA%\maplibre-native-ffi and LWJGL its own into
        // %TEMP%: unsigned code in a user-writable folder, outside the package's signature. An MSIX install folder is
        // read-only, which is all a loader needs. Only the map apps carry these jars; any other app is untouched.
        // ⚠⚠ The engine's companions (`dxcompiler.dll`, `vcruntime140.dll`) stay BESIDE it: the engine's loader
        // loads them from the engine's own folder before the engine. ⚠⚠ A native this does not know fails the build,
        // so a new one is audited here rather than unpacked at run time.
        fun stageWindowsMapNatives(appDir: File, cfg: File) {
            val engineDir = "META-INF/maplibre-native-ffi/natives-windows-x64/"
            val engineFiles = setOf("maplibre-native-c.dll", "dxcompiler.dll", "vcruntime140.dll")
            val lwjglDir = "windows/x64/org/lwjgl/"
            val lwjglFiles = setOf("lwjgl.dll", "opengl/lwjgl_opengl.dll")
            val engineTarget = "native/maplibre/maplibre-native-c.dll"
            val staged = mutableListOf<String>()
            appDir.listFiles { f -> f.isFile && f.name.endsWith(".jar") }.orEmpty().sortedBy { it.name }.forEach { jar ->
                val names = ZipFile(jar).use { zip -> zip.entries().asSequence().filterNot { it.isDirectory }.map { it.name }.toList() }
                val engine = names.filter { it.startsWith("META-INF/maplibre-native-ffi/natives-") }
                val lwjgl = names.filter { it.startsWith("windows/") && "/org/lwjgl/" in it }
                if (engine.isEmpty() && lwjgl.isEmpty()) return@forEach
                // LWJGL's checksum and commit sidecars, meaningless without the DLL they describe.
                val sidecars = names.filter { it.startsWith("META-INF/windows/") && "/org/lwjgl/" in it }
                val unknown = engine.filterNot { it.startsWith(engineDir) && it.removePrefix(engineDir) in engineFiles } +
                    lwjgl.filterNot { it.startsWith(lwjglDir) && it.removePrefix(lwjglDir) in lwjglFiles }
                check(unknown.isEmpty()) {
                    "${jar.name} carries natives the MSIX does not stage: ${unknown.joinToString()}. Audit them, then add them " +
                        "to stageWindowsMapNatives (gradle/desktop-msix.gradle.kts)"
                }
                ZipFile(jar).use { zip ->
                    val moves = engine.map { it to "native/maplibre/" + it.substringAfterLast('/') } +
                        lwjgl.map { it to "native/lwjgl/" + it.substringAfterLast('/') }
                    moves.forEach { (entry, target) ->
                        check(target !in staged) { "two jars carry $target" }
                        val out = File(appDir, target)
                        out.parentFile.mkdirs()
                        zip.getInputStream(zip.getEntry(entry)).use { input -> out.outputStream().use { input.copyTo(it) } }
                        staged += target
                    }
                }
                val drop = (engine + lwjgl + sidecars).toSet()
                val rewritten = File(jar.parentFile, "${jar.name}.staged")
                ZipFile(jar).use { zip ->
                    ZipOutputStream(rewritten.outputStream().buffered()).use { out ->
                        zip.entries().asSequence().filterNot { it.name in drop }.forEach { entry ->
                            out.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                            if (!entry.isDirectory) zip.getInputStream(entry).use { it.copyTo(out) }
                            out.closeEntry()
                        }
                    }
                }
                check(jar.delete() && rewritten.renameTo(jar)) { "could not replace ${jar.name} with its natives removed" }
            }
            if (staged.isEmpty()) return
            check(engineTarget in staged && "native/lwjgl/lwjgl.dll" in staged) {
                "the map's natives are incomplete: staged ${staged.joinToString()}"
            }
            // `StagedMapLibreNative` hands the engine to its explicit loader; LWJGL reads its folder itself.
            val properties = mapOf(
                "tenshu.maplibre.library" to "\$APPDIR/$engineTarget",
                "org.lwjgl.librarypath" to "\$APPDIR/native/lwjgl",
            )
            check(cfg.isFile) { "no launcher .cfg at $cfg" }
            val lines = cfg.readLines().filterNot { line -> properties.keys.any { line.startsWith("java-options=-D$it=") } }.toMutableList()
            val section = lines.indexOf("[JavaOptions]")
            check(section >= 0) { "${cfg.name} has no [JavaOptions] section" }
            properties.entries.forEachIndexed { i, (key, value) -> lines.add(section + 1 + i, "java-options=-D$key=$value") }
            cfg.writeText(lines.joinToString("\r\n") + "\r\n")
            logger.lifecycle("Staged the map's natives in the package: ${staged.sorted().joinToString()}")
        }

        // ── Layout: the app-image as-is, plus the manifest and the assets it names ──
        layoutDir.deleteRecursively()
        appImage.copyRecursively(layoutDir)
        // The native tray agent, beside the launcher, where Control's `WindowsTrayAgent` looks for it.
        trayAgentDir?.let { dir ->
            check(File(dir, "tray-agent.exe").isFile) { "publishTrayAgent produced no tray-agent.exe in $dir" }
            // Without its .pdb: a debugging aid, not something to ship to every user's disk.
            dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".pdb", ignoreCase = true) }.forEach {
                it.copyTo(File(layoutDir, "tray-agent/" + it.relativeTo(dir).path), overwrite = true)
            }
        }
        stageWindowsMapNatives(File(layoutDir, "app"), File(layoutDir, "app/$executable.cfg"))
        val assets = File(layoutDir, "Assets").apply { mkdirs() }

        // The logos, qualified by size (`.targetsize-N`, `.scale-N`); the manifest names the bare files and
        // resources.pri (built below) resolves them.
        val logos = msixLogos.listFiles { f -> f.isFile && f.name.endsWith(".png") }.orEmpty()
        for (base in listOf("Square44x44Logo", "Square150x150Logo", "StoreLogo")) {
            check(logos.any { it.name.startsWith("$base.") }) {
                "no $base in $msixLogos — run scripts/windows-app-icons.py (docs/adr/0026-app-icon-system.md §6b)"
            }
        }
        logos.forEach { it.copyTo(File(assets, it.name), overwrite = true) }

        // Windows 10 1809, the Windows App SDK's floor. ⚠ Must equal the tray agent's TargetPlatformMinVersion
        // (TrayAgent.csproj): the Store offers the package to every Windows build >= this, so an API the agent calls
        // unguarded above it crashes there.
        val minWindows = "10.0.17763.0"
        fun xml(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
        // The tray agent posts Control's toasts (desktop-windows-port.md §3.9 T2). A click is delivered over COM to
        // the activator declared here, which Windows starts if the agent is not running. ⚠ The CLSID is the
        // package's toast activator identity: never change it, or toasts already in the notification center stop
        // answering clicks.
        // Start at login (desktop-windows-port.md §3.5) is the package's startup task, also aimed at the agent: it
        // puts the icon up and starts Control hidden. ⚠ Off until the user turns it on (`Enabled="false"`): the
        // Store expects consent, as the Mac App Store does. ⚠ TaskId is `LoginStart.TaskId`; never rename it.
        val toastActivator = "6E0B6C0B-3F1D-4C1F-9C61-2F0E7A9B5D41"
        // Drive in File Explorer (desktop-windows-port.md §7.9, X2): the sync root's thumbnail handler, served by the
        // agent too (`ThumbnailProvider.Clsid`). Windows applies a package's cloudFiles handlers to the sync roots that
        // package registers — Control registers Tenshu Drive. ⚠ Never change the CLSID without changing the agent's.
        val thumbnailProvider = "A7C1E2B4-5D3F-4E9A-8B60-2C4D7F1E9A35"
        // ⚠ The schema requires the custom-state, extended-property and banners handlers beside it; we implement none,
        // so they name the null CLSID, which COM cannot create.
        val noHandler = "00000000-0000-0000-0000-000000000000"
        // One `<uap:Extension>` per declared file type; Windows passes the opened file as the first argument.
        val fileTypeExtensions = fileTypes.joinToString("\n") { (extension, mime, label) ->
            """
            <uap:Extension Category="windows.fileTypeAssociation">
              <uap:FileTypeAssociation Name="$extension">
                <uap:DisplayName>${xml(label)}</uap:DisplayName>
                <uap:SupportedFileTypes>
                  <uap:FileType ContentType="${xml(mime)}">.$extension</uap:FileType>
                </uap:SupportedFileTypes>
              </uap:FileTypeAssociation>
            </uap:Extension>
            """.trimIndent()
        }
        val trayAgentExtensions = if (trayAgentDir == null) "" else """
                    <com:Extension Category="windows.comServer">
                      <com:ComServer>
                        <com:ExeServer Executable="tray-agent\tray-agent.exe" DisplayName="${xml(displayName)}" Arguments="----AppNotificationActivated:">
                          <com:Class Id="$toastActivator" />
                        </com:ExeServer>
                        <com:ExeServer Executable="tray-agent\tray-agent.exe" DisplayName="${xml(displayName)}" Arguments="--thumbnail-server">
                          <com:Class Id="$thumbnailProvider" />
                        </com:ExeServer>
                      </com:ComServer>
                    </com:Extension>
                    <desktop3:Extension Category="windows.cloudFiles">
                      <desktop3:CloudFiles>
                        <desktop3:CustomStateHandler Clsid="$noHandler" />
                        <desktop3:ThumbnailProviderHandler Clsid="$thumbnailProvider" />
                        <desktop3:ExtendedPropertyHandler Clsid="$noHandler" />
                        <desktop3:BannersHandler Clsid="$noHandler" />
                        <desktop3:CloudFilesContextMenus />
                      </desktop3:CloudFiles>
                    </desktop3:Extension>
                    <desktop:Extension Category="windows.toastNotificationActivation">
                      <desktop:ToastNotificationActivation ToastActivatorCLSID="$toastActivator" />
                    </desktop:Extension>
                    <desktop:Extension Category="windows.startupTask" Executable="tray-agent\tray-agent.exe" EntryPoint="Windows.FullTrustApplication">
                      <desktop:StartupTask TaskId="TenshuControl" Enabled="false" DisplayName="${xml(displayName)}" />
                    </desktop:Extension>
        """.trimIndent()
        val extensionBodies = listOf(fileTypeExtensions, trayAgentExtensions).filter { it.isNotBlank() }
        val applicationExtensions = if (extensionBodies.isEmpty()) "" else
            ("<Extensions>\n" + extensionBodies.joinToString("\n").prependIndent("  ") + "\n</Extensions>")
                .prependIndent(" ".repeat(18)).trimStart()
        // ⚠ Indented deeper than the manifest template below: that template is trimIndent()-ed AFTER this is
        // interpolated, so a shallower line here would lower its margin and push `<?xml` off column 0 — which
        // makes the manifest invalid XML.
        File(layoutDir, "AppxManifest.xml").writeText(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <Package
              xmlns="http://schemas.microsoft.com/appx/manifest/foundation/windows10"
              xmlns:uap="http://schemas.microsoft.com/appx/manifest/uap/windows10"
              xmlns:rescap="http://schemas.microsoft.com/appx/manifest/foundation/windows10/restrictedcapabilities"
              xmlns:com="http://schemas.microsoft.com/appx/manifest/com/windows10"
              xmlns:desktop="http://schemas.microsoft.com/appx/manifest/desktop/windows10"
              xmlns:desktop3="http://schemas.microsoft.com/appx/manifest/desktop/windows10/3"
              IgnorableNamespaces="uap rescap com desktop desktop3">
              <Identity Name="${xml(identityName)}" Publisher="${xml(publisher)}" Version="$version" ProcessorArchitecture="x64" />
              <Properties>
                <DisplayName>${xml(displayName)}</DisplayName>
                <PublisherDisplayName>${xml(publisherDisplayName)}</PublisherDisplayName>
                <Logo>Assets\StoreLogo.png</Logo>
              </Properties>
              <Dependencies>
                <TargetDeviceFamily Name="Windows.Desktop" MinVersion="$minWindows" MaxVersionTested="10.0.26100.0" />
            ${windowsAppRuntime?.let { (name, min) -> "    <PackageDependency Name=\"$name\" MinVersion=\"$min\" Publisher=\"CN=Microsoft Corporation, O=Microsoft Corporation, L=Redmond, S=Washington, C=US\" />" }.orEmpty()}
              </Dependencies>
              <Resources>
                <Resource Language="en-us" />
                <Resource Language="de-de" />
              </Resources>
              <Applications>
                <Application Id="${xml(appId)}" Executable="${xml(executable)}.exe" EntryPoint="Windows.FullTrustApplication">
                  <uap:VisualElements DisplayName="${xml(displayName)}" Description="${xml(displayName)}"
                    BackgroundColor="transparent" Square150x150Logo="Assets\Square150x150Logo.png" Square44x44Logo="Assets\Square44x44Logo.png" />
            $applicationExtensions
                </Application>
              </Applications>
              <Capabilities>
                <rescap:Capability Name="runFullTrust" />
              </Capabilities>
            </Package>
            """.trimIndent() + "\n",
        )

        // ── Tools ──
        // A tools directory must hold makeappx and makepri (signtool only when signing).
        fun hasTools(dir: File) = File(dir, "makeappx.exe").isFile && File(dir, "makepri.exe").isFile
        fun sdkBin(): File? {
            sdkBinOverride?.let { return File(it).takeIf(::hasTools) }
            val kits = File("C:/Program Files (x86)/Windows Kits/10/bin")
            kits.listFiles()?.map { File(it, "x64") }?.filter(::hasTools)?.maxByOrNull { it.path }?.let { return it }
            val nuget = File(userHome, ".nuget/packages/microsoft.windows.sdk.buildtools")
            return nuget.walkTopDown().maxDepth(5)
                .filter { it.isDirectory && it.name == "x64" && hasTools(it) }
                .maxByOrNull { it.path }
        }
        val bin = sdkBin() ?: error(
            "makeappx.exe + makepri.exe not found. Install the Windows SDK (or the NuGet package " +
                "Microsoft.Windows.SDK.BuildTools) or pass -Ptenshu.windowsSdkBin=<dir with makeappx.exe, makepri.exe " +
                "and signtool.exe>. Layout left at $layoutDir",
        )
        fun run(vararg command: String): String {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "${File(command[0]).name} failed:\n$output" }
            // A success can still carry warnings (makeappx validates the manifest against the schema): surface them.
            output.lines().filter { it.contains("warning", ignoreCase = true) }.forEach { logger.warn("${File(command[0]).name}: $it") }
            return output
        }

        // resources.pri: without it Windows resolves only the manifest's literal file names, and none exists —
        // the qualified logos would all be invisible. Indexed from a copy holding only the manifest and the
        // logos, so the index does not catalogue every jar and runtime file of the app-image as a "resource".
        priDir.deleteRecursively()
        File(layoutDir, "AppxManifest.xml").copyTo(File(priDir, "project/AppxManifest.xml"))
        assets.copyRecursively(File(priDir, "project/Assets"))
        val priConfig = File(priDir, "priconfig.xml")
        // ⚠ The languages here and in <Resources> are the ones the Store will list the app in: the apps ship English
        // and German (composeResources values-de; store/<app>/de-DE), so both are declared. Add a language to both.
        run(File(bin, "makepri.exe").path, "createconfig", "/cf", priConfig.path, "/dq", "en-US_de-DE", "/pv", "10.0.0", "/o")
        run(
            File(bin, "makepri.exe").path, "new", "/pr", File(priDir, "project").path, "/cf", priConfig.path,
            "/mn", File(priDir, "project/AppxManifest.xml").path, "/of", File(layoutDir, "resources.pri").path, "/o",
        )

        msixFile.parentFile.mkdirs()
        msixFile.delete()
        run(File(bin, "makeappx.exe").path, "pack", "/o", "/d", layoutDir.path, "/p", msixFile.path)

        val id = publisherId
        when {
            storeDryRun -> logger.warn("STORE DRY RUN — provisional identity, NEVER upload: $msixFile")
            store -> logger.lifecycle("Store MSIX (unsigned — the Store re-signs), for Partner Center: $msixFile")
            direct -> {
                // /s My = Cert:\CurrentUser\My, where msix-release-cert.ps1 imports the key non-exportable.
                run(
                    File(bin, "signtool.exe").path, "sign", "/fd", "SHA256", "/sha1", certThumbprint!!, "/s", "My",
                    "/tr", timestampUrl, "/td", "SHA256", msixFile.path,
                )
                logger.lifecycle("Signed + timestamped direct-download MSIX: $msixFile")
            }
            certPfx != null -> {
                run(File(bin, "signtool.exe").path, "sign", "/fd", "SHA256", "/f", certPfx, "/p", certPassword, msixFile.path)
                logger.lifecycle("Signed MSIX: $msixFile")
            }
            else -> logger.warn("UNSIGNED MSIX (no certificate configured): $msixFile — Windows will refuse to install it. See scripts/windows/msix-test-cert.ps1.")
        }
        logger.lifecycle("Package family name: ${identityName}_$id")
        logger.lifecycle("Publisher id for Control's peer gate: -Ptenshu.windowsPublisherIds=$id")
        if (!store && id !in compiledPublisherIds) {
            // The side-load loop is two builds: the first prints the id, the second compiles it in.
            logger.warn("⚠ This build's peer gates were compiled WITHOUT $id — the installed apps will refuse each other. Rebuild with -Ptenshu.windowsPublisherIds=$id.")
        }
    }
}
