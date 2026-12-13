// The Linux download pages, `/apps/<app>/download/linux/<lang>` (desktop-linux-port.md §5.1, §13.5, §15):
// one page per app and language, built by the support-page generator (generate.ts buildLinuxDownloads)
// like the Windows pages (windowsDownload.ts), whose rules this follows.
//
//   - The release comes from the committed `store/linux-release.json`, read at BUILD time: no runtime
//     fetch, so no CSP change. The publish step writes it (schema 1, the shape [loadLinuxRelease] checks).
//   - ⚠ No file, or no `tenshu-<app>` package in it, renders "not available yet" and gives no commands.
//     A malformed file fails the build.
//   - There is no file to download: the page hands out the commands that add Tenshu's own APT
//     repository (§5.1) and install one package. ⚠⚠ The key goes to /etc/apt/keyrings/ and the source
//     names it with `Signed-By:`, so it is trusted for this repository only, never system-wide; the page
//     prints the key's fingerprint so the reader can check what they trust, and says what trusting means.
//     ⚠ Every URL in those commands comes from the manifest and is pinned to https://releases.tenshu.app/
//     with a narrow character set, because the reader pastes it into a root shell.
//   - Every app depends on `tenshu-control` of the same version (§4.2): installing an app brings Control,
//     and `apt remove tenshu-control` removes every Tenshu app (§13.5).
//
// English is the source; German and French are translations nobody has read yet (`reviewed: false`).
// No em dash in the copy (the maintainer's rule for public text).
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'

/** Every desktop app, in scripts/lib/app-catalogue.sh order (Control first); a page exists for each. */
export const LINUX_APPS = ['control', 'drive', 'maps', 'home', 'calendar', 'timeline', 'mia', 'photos', 'fit', 'contacts'] as const
export type LinuxApp = (typeof LINUX_APPS)[number]

const NAMES: Record<LinuxApp, string> = {
  control: 'Control',
  drive: 'Drive',
  maps: 'Maps',
  home: 'Home',
  calendar: 'Calendar',
  timeline: 'Timeline',
  mia: 'Mia',
  photos: 'Photos',
  fit: 'Fit',
  contacts: 'Contacts',
}

/** The Debian architectures a release may carry, in the order a page lists them. */
export const LINUX_ARCHITECTURES = ['amd64', 'arm64'] as const
export type LinuxArchitecture = (typeof LINUX_ARCHITECTURES)[number]

export const LINUX_DOWNLOAD_LANGUAGES = ['en', 'de', 'fr'] as const

/** The committed release manifest, under `store/`. */
export const LINUX_RELEASE_FILE = 'linux-release.json'

/** Where the keyring and the source go on the reader's machine (desktop-linux-port.md §5.1, §15.1). */
export const LINUX_KEYRING_PATH = '/etc/apt/keyrings/tenshu-archive-keyring.gpg'
export const LINUX_SOURCES_PATH = '/etc/apt/sources.list.d/tenshu.sources'

export interface LinuxPackage {
  readonly name: string
  readonly architecture: LinuxArchitecture
  readonly version: string
  readonly bytes: number
  readonly sha256: string
}

/** `store/linux-release.json`, schema 1. One version for every package (HR #9, §15.1). */
export interface LinuxRelease {
  readonly schema: 1
  readonly version: string
  readonly published: string
  readonly repository: string
  readonly suite: string
  readonly component: string
  readonly architectures: readonly LinuxArchitecture[]
  readonly keyring: { readonly url: string; readonly sha256: string; readonly fingerprint: string }
  readonly sources: { readonly url: string; readonly sha256: string }
  readonly packages: readonly LinuxPackage[]
}

/** https://releases.tenshu.app/ and a path of plain characters only: it is pasted into a root shell. */
const RELEASE_URL = /^https:\/\/releases\.tenshu\.app\/[A-Za-z0-9._~/-]*$/
const SHA256 = /^[0-9a-f]{64}$/

/**
 * The release, or null when no file is committed yet. ⚠ Throws on anything malformed: a broken
 * manifest must fail the build, never publish a page with a wrong command, URL or fingerprint.
 */
export function loadLinuxRelease(storeDir: string): LinuxRelease | null {
  const path = join(storeDir, LINUX_RELEASE_FILE)
  if (!existsSync(path)) return null
  const where = `store/${LINUX_RELEASE_FILE}`
  let raw: unknown
  try {
    raw = JSON.parse(readFileSync(path, 'utf8'))
  } catch {
    throw new Error(`${where}: not JSON`)
  }
  const fail = (what: string): never => {
    throw new Error(`${where}: ${what}`)
  }
  const url = (value: unknown, what: string, suffix: string): string => {
    if (typeof value !== 'string' || !RELEASE_URL.test(value) || value.includes('..') || !value.endsWith(suffix)) {
      fail(`${what} must be an https://releases.tenshu.app/ URL ending in "${suffix}"`)
    }
    return value as string
  }
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) fail('not an object')
  const r = raw as Record<string, unknown>
  if (r.schema !== 1) fail(`schema must be 1, got ${JSON.stringify(r.schema)}`)
  if (typeof r.version !== 'string' || !/^\d+\.\d+\.\d+$/.test(r.version)) fail('version must be x.y.z')
  if (typeof r.published !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(r.published)) fail('published must be YYYY-MM-DD')
  const repository = url(r.repository, 'repository', '')
  if (repository.endsWith('/')) fail('repository must not end in "/"')
  if (typeof r.suite !== 'string' || !/^[a-z0-9-]+$/.test(r.suite)) fail('suite must be a plain name')
  if (typeof r.component !== 'string' || !/^[a-z0-9-]+$/.test(r.component)) fail('component must be a plain name')
  const archs = r.architectures
  if (!Array.isArray(archs) || archs.length === 0) fail('architectures must be a non-empty list')
  for (const a of archs as unknown[]) {
    if (!(LINUX_ARCHITECTURES as readonly unknown[]).includes(a)) fail(`unknown architecture ${JSON.stringify(a)} (known: ${LINUX_ARCHITECTURES.join(', ')})`)
  }
  if (new Set(archs as unknown[]).size !== (archs as unknown[]).length) fail('architectures must not repeat')
  const architectures = LINUX_ARCHITECTURES.filter((a) => (archs as unknown[]).includes(a))
  const k = r.keyring
  if (typeof k !== 'object' || k === null) fail('keyring must be an object')
  const keyring = k as Record<string, unknown>
  const keyringUrl = url(keyring.url, 'keyring.url', '.gpg')
  if (typeof keyring.sha256 !== 'string' || !SHA256.test(keyring.sha256)) fail('keyring.sha256 must be 64 lowercase hex')
  if (typeof keyring.fingerprint !== 'string' || !/^[0-9A-F]{40}$/.test(keyring.fingerprint)) fail('keyring.fingerprint must be 40 upper-case hex')
  const s = r.sources
  if (typeof s !== 'object' || s === null) fail('sources must be an object')
  const sources = s as Record<string, unknown>
  const sourcesUrl = url(sources.url, 'sources.url', '.sources')
  if (typeof sources.sha256 !== 'string' || !SHA256.test(sources.sha256)) fail('sources.sha256 must be 64 lowercase hex')
  if (!Array.isArray(r.packages) || r.packages.length === 0) fail('packages must be a non-empty list')
  const version = r.version as string
  const seen = new Set<string>()
  const packages: LinuxPackage[] = (r.packages as unknown[]).map((value, i) => {
    const bad = (what: string): never => fail(`packages[${i}]: ${what}`)
    if (typeof value !== 'object' || value === null) bad('not an object')
    const p = value as Record<string, unknown>
    if (typeof p.name !== 'string' || !/^tenshu-[a-z]+$/.test(p.name)) bad('name must be tenshu-<app>')
    const name = p.name as string
    if (!(LINUX_APPS as readonly string[]).includes(name.slice('tenshu-'.length))) bad(`unknown app "${name}"`)
    if (!(architectures as readonly unknown[]).includes(p.architecture)) bad(`${name}: architecture must be one of the release's (${architectures.join(', ')})`)
    if (p.version !== version) bad(`${name}: version must be the release's, ${version}`)
    if (!Number.isInteger(p.bytes) || (p.bytes as number) <= 0) bad(`${name}: bytes must be a positive integer`)
    if (typeof p.sha256 !== 'string' || !SHA256.test(p.sha256)) bad(`${name}: sha256 must be 64 lowercase hex`)
    const key = `${name}/${p.architecture as string}`
    if (seen.has(key)) bad(`${key} is listed twice`)
    seen.add(key)
    return { name, architecture: p.architecture as LinuxArchitecture, version, bytes: p.bytes as number, sha256: p.sha256 as string }
  })
  // Every app depends on Control of the same version (§4.2): an architecture without it installs nothing.
  for (const a of architectures) {
    if (!seen.has(`tenshu-control/${a}`)) fail(`tenshu-control is missing for ${a}`)
  }
  return {
    schema: 1,
    version,
    published: r.published as string,
    repository,
    suite: r.suite as string,
    component: r.component as string,
    architectures,
    keyring: { url: keyringUrl, sha256: keyring.sha256 as string, fingerprint: keyring.fingerprint as string },
    sources: { url: sourcesUrl, sha256: sources.sha256 as string },
    packages,
  }
}

/** The app's packages in the release, in [LINUX_ARCHITECTURES] order; empty when it is not released. */
export function linuxPackagesOf(release: LinuxRelease | null, app: LinuxApp): readonly LinuxPackage[] {
  if (!release) return []
  return LINUX_ARCHITECTURES.flatMap((a) => release.packages.filter((p) => p.name === `tenshu-${app}` && p.architecture === a))
}

/** An app is available on Linux when the release lists its package. */
export function linuxAppReleased(release: LinuxRelease | null, app: LinuxApp): boolean {
  return linuxPackagesOf(release, app).length > 0
}

export function linuxDownloadUrl(app: string, lang: string): string {
  return `/apps/${app}/download/linux/${lang}`
}

/** `/apps/<app>/download/linux`: x-default, and the URL Caddy 302s by Accept-Language. */
export function linuxDownloadNeutralUrl(app: string): string {
  return `/apps/${app}/download/linux`
}

export function linuxAppName(app: LinuxApp): string {
  return NAMES[app]
}

/**
 * The first block: the key and the source, and nothing installed yet (desktop-linux-port.md §5.1).
 *
 * ⚠⚠ Two blocks with the key check between them, never one: a package's install scripts run as root,
 * so the reader checks the key before anything signed by it is installed.
 * `curl -o` writes no file when the download fails, where `curl | sudo tee` would leave an empty one;
 * the `chmod` keeps both readable by apt whatever the reader's umask is.
 */
export function linuxRepositoryCommands(release: LinuxRelease): string {
  return [
    'sudo install -d -m 755 /etc/apt/keyrings',
    `sudo curl -fsSL -o ${LINUX_KEYRING_PATH} ${release.keyring.url}`,
    `sudo curl -fsSL -o ${LINUX_SOURCES_PATH} ${release.sources.url}`,
    `sudo chmod 644 ${LINUX_KEYRING_PATH} ${LINUX_SOURCES_PATH}`,
  ].join('\n')
}

/**
 * The second block, once the key is checked. ⚠ The keyring package is named, so apt marks it as asked
 * for: as a mere dependency of Control it would be autoremoved with the apps, and the key left behind
 * would stay trusted and never updated again (desktop-linux-port.md §15.4).
 */
export function linuxInstallCommands(app: LinuxApp): string {
  return ['sudo apt update', `sudo apt install tenshu-archive-keyring tenshu-${app}`].join('\n')
}

export interface LinuxDownloadPage {
  readonly reviewed: boolean
  readonly title: (name: string) => string
  readonly description: (name: string) => string
  readonly lede: string
  readonly earlyNote: string
  /** What the commands install; [name] is the app's, for an app other than Control. */
  readonly installs: (isControl: boolean, name: string) => string
  readonly updates: string
  /** "Version 1.0.5 · Ubuntu 24.04 LTS or 26.04 LTS" */
  readonly meta: (version: string) => string
  /** [sizes] is the list of "142 MB on amd64"; [withControl] when Control's package is counted in. */
  readonly sizes: (sizes: string, withControl: boolean) => string
  readonly sizeOn: (size: string, arch: string) => string
  readonly notYet: string
  readonly sectionNotYet: string
  readonly installHeading: string
  readonly installIntro: string
  /** Between the key check and the second block. */
  readonly installStep: string
  /** First under the Install heading, on every app's page but Control's: Control installed means the repository is set up. */
  readonly installAgain: (command: string) => string
  readonly installAfter: (isControl: boolean, name: string) => string
  readonly keyHeading: string
  readonly keyCheck: (command: string) => string
  readonly keyFingerprint: (fingerprint: string) => string
  readonly keyWrong: (command: string) => string
  readonly keyMeaning: string
  readonly keyFiles: (keyringSha: string, sourcesSha: string) => string
  readonly updateHeading: string
  readonly update: readonly string[]
  readonly uninstallHeading: string
  readonly uninstall: readonly string[]
  readonly uninstallNote: string
  readonly requirementsHeading: string
  readonly requirements: readonly string[]
  /** [archs] is the list of architecture labels the release carries for this app. */
  readonly requirementsArch: (archs: string) => string
  readonly archLabel: Record<LinuxArchitecture, string>
  readonly allAppsHeading: string
  readonly allAppsNotYet: string
  readonly closing: string
  readonly size: (bytes: number) => string
}

const mb = (bytes: number, decimal: string) => {
  const value = bytes / 1_000_000
  return value >= 10 ? Math.round(value).toString() : value.toFixed(1).replace('.', decimal)
}

const SUPPORT = '<a href="mailto:support@tenshu.app">support@tenshu.app</a>'
const code = (text: string) => `<code>${text}</code>`
const SHOW_KEYS = `gpg --show-keys ${LINUX_KEYRING_PATH}`
const REMOVE_SOURCE = `sudo rm ${LINUX_KEYRING_PATH} ${LINUX_SOURCES_PATH}`
/**
 * Once anything is installed, the keyring package owns the key and the source: purging it removes both
 * (desktop-linux-port.md §15.4). Before that, while the key is unchecked, [REMOVE_SOURCE] does it.
 */
const STOP_REPOSITORY = 'sudo apt purge tenshu-archive-keyring'
const SYSTEMS = 'Ubuntu 24.04 LTS or 26.04 LTS'

const en: LinuxDownloadPage = {
  reviewed: true,
  title: (name) => `Install Tenshu ${name} on Linux`,
  description: (name) => `Install Tenshu ${name} on Ubuntu from Tenshu's own APT repository: add the repository, check its key, and install the app.`,
  lede: 'For PCs with Ubuntu 24.04 LTS or Ubuntu 26.04 LTS. Install the app from a terminal.',
  earlyNote: 'This is an early release for Linux. It is not in App Center or the Snap Store: the apps come from Tenshu\'s own APT repository, which you add once.',
  installs: (isControl, name) =>
    isControl
      ? 'This installs Tenshu Control, which holds your keys and connects your devices. Every other Tenshu app works through it.'
      : `This installs Tenshu ${name} and Tenshu Control. Control holds your keys and connects your devices; every Tenshu app works through it.`,
  updates: 'Both come from Tenshu\'s own APT repository, which then keeps them up to date through your system\'s normal updates.',
  meta: (v) => `Version ${v} · ${SYSTEMS}`,
  sizes: (sizes, withControl) => (withControl ? `Download with Control: ${sizes}` : `Download: ${sizes}`),
  sizeOn: (size, arch) => `${size} on ${arch}`,
  notYet: 'Not available yet. The commands will appear here once this app is released for Linux.',
  sectionNotYet: 'This appears here once this app is released for Linux.',
  installHeading: 'Install',
  installIntro: 'Open a terminal, paste these lines and press Enter. They add Tenshu\'s repository and its key, and install nothing yet; sudo asks for your password.',
  installStep: 'If the fingerprint matches, install the app:',
  installAgain: (command) => `Already have Tenshu Control on this PC? Then Tenshu's repository is set up already, and ${command} is all you need. If not, start here.`,
  installAfter: (isControl, name) =>
    isControl
      ? 'Then open Tenshu Control from your applications. It guides you through setting up.'
      : `Then open Tenshu Control from your applications and set it up, if you have not yet. Tenshu ${name} finds Control on its own.`,
  keyHeading: 'Check the key',
  keyCheck: (command) => `Before you install anything, check that the key you just saved is ours. Run ${command}.`,
  keyFingerprint: (f) => `Under the line that starts with pub, it must show this fingerprint: <code class="break-all" data-fingerprint>${f}</code>`,
  keyWrong: (command) => `If it shows another one, stop here: remove the key and the source with ${command}, and write to us.`,
  keyMeaning: 'What this means: your system will install packages from Tenshu\'s repository only if this key signed them. The source names the key, so the key is trusted for this repository only, not system-wide: it cannot vouch for packages from Ubuntu or any other source.',
  keyFiles: (k, s) => `For the careful: ${code('sha256sum')} of the key file must be <code class="break-all">${k}</code>, and of the source file <code class="break-all">${s}</code>.`,
  updateHeading: 'Update',
  update: [
    'Updates arrive with your system\'s other updates, in Software Updater or with sudo apt upgrade. You do not need to come back here.',
    'Control and every Tenshu app always update together, to the same version.',
  ],
  uninstallHeading: 'Uninstall',
  uninstall: [
    'In Tenshu Control, open Settings and choose <strong>Forget this device</strong>. The device leaves your realm and Control empties its store.',
    `Run ${code('sudo apt remove tenshu-control')}. It removes every Tenshu app with it.`,
    `Delete the folder ${code('~/.tenshu')} in your home folder to remove what is left of your data on this PC.`,
  ],
  uninstallNote: `To stop using the repository as well, run ${code(STOP_REPOSITORY)}. It removes the key and the source with it.`,
  requirementsHeading: 'Requirements',
  requirements: ['Ubuntu 24.04 LTS or Ubuntu 26.04 LTS, with the standard GNOME desktop.', 'An administrator account (sudo), to add the repository and install.'],
  requirementsArch: (archs) => `A 64-bit PC: ${archs}.`,
  archLabel: { amd64: 'Intel or AMD (amd64)', arm64: 'Arm (arm64)' },
  allAppsHeading: 'All Tenshu apps for Linux',
  allAppsNotYet: 'not available yet',
  closing: `Something not working? Write to us at ${SUPPORT}.`,
  size: (b) => `${mb(b, '.')} MB`,
}

const de: LinuxDownloadPage = {
  reviewed: false,
  title: (name) => `Tenshu ${name} unter Linux installieren`,
  description: (name) => `Tenshu ${name} unter Ubuntu aus Tenshus eigener APT-Paketquelle installieren: Paketquelle hinzufügen, ihren Schlüssel prüfen und die App installieren.`,
  lede: 'Für PCs mit Ubuntu 24.04 LTS oder Ubuntu 26.04 LTS. Installiere die App über ein Terminal.',
  earlyNote: 'Dies ist eine frühe Version für Linux. Sie ist nicht im App Center oder im Snap Store: Die Apps kommen aus Tenshus eigener APT-Paketquelle, die du einmal hinzufügst.',
  installs: (isControl, name) =>
    isControl
      ? 'Das installiert Tenshu Control, das deine Schlüssel verwahrt und deine Geräte verbindet. Jede andere Tenshu-App arbeitet darüber.'
      : `Das installiert Tenshu ${name} und Tenshu Control. Control verwahrt deine Schlüssel und verbindet deine Geräte; jede Tenshu-App arbeitet darüber.`,
  updates: 'Beide kommen aus Tenshus eigener APT-Paketquelle, die sie danach mit den normalen Updates deines Systems aktuell hält.',
  meta: (v) => `Version ${v} · Ubuntu 24.04 LTS oder 26.04 LTS`,
  sizes: (sizes, withControl) => (withControl ? `Download mit Control: ${sizes}` : `Download: ${sizes}`),
  sizeOn: (size, arch) => `${size} auf ${arch}`,
  notYet: 'Noch nicht verfügbar. Die Befehle erscheinen hier, sobald diese App für Linux erscheint.',
  sectionNotYet: 'Das erscheint hier, sobald diese App für Linux erscheint.',
  installHeading: 'Installieren',
  installIntro: 'Öffne ein Terminal, füge diese Zeilen ein und drücke die Eingabetaste. Sie fügen Tenshus Paketquelle und ihren Schlüssel hinzu und installieren noch nichts; sudo fragt nach deinem Passwort.',
  installStep: 'Stimmt der Fingerabdruck, installiere die App:',
  installAgain: (command) => `Ist Tenshu Control schon auf diesem PC? Dann ist Tenshus Paketquelle schon eingerichtet, und ${command} genügt. Wenn nicht, fang hier an.`,
  installAfter: (isControl, name) =>
    isControl
      ? 'Öffne danach Tenshu Control aus deinen Anwendungen. Es führt dich durch die Einrichtung.'
      : `Öffne danach Tenshu Control aus deinen Anwendungen und richte es ein, falls noch nicht geschehen. Tenshu ${name} findet Control von selbst.`,
  keyHeading: 'Den Schlüssel prüfen',
  keyCheck: (command) => `Bevor du etwas installierst, prüfe, ob der gerade gespeicherte Schlüssel von uns ist. Führe ${command} aus.`,
  keyFingerprint: (f) => `Unter der Zeile, die mit pub beginnt, muss dieser Fingerabdruck stehen: <code class="break-all" data-fingerprint>${f}</code>`,
  keyWrong: (command) => `Zeigt er einen anderen, hör hier auf: Entferne Schlüssel und Paketquelle mit ${command} und schreib uns.`,
  keyMeaning: 'Was das bedeutet: Dein System installiert Pakete aus Tenshus Paketquelle nur, wenn dieser Schlüssel sie signiert hat. Die Paketquelle nennt den Schlüssel, er gilt also nur für diese Paketquelle, nicht systemweit: Für Pakete von Ubuntu oder aus anderen Quellen bürgt er nicht.',
  keyFiles: (k, s) => `Für Vorsichtige: ${code('sha256sum')} der Schlüsseldatei muss <code class="break-all">${k}</code> ergeben, der Quelldatei <code class="break-all">${s}</code>.`,
  updateHeading: 'Aktualisieren',
  update: [
    'Updates kommen mit den anderen Updates deines Systems, in der Aktualisierungsverwaltung oder mit sudo apt upgrade. Du musst dafür nicht hierher zurückkommen.',
    'Control und alle Tenshu-Apps werden immer gemeinsam auf dieselbe Version aktualisiert.',
  ],
  uninstallHeading: 'Deinstallieren',
  uninstall: [
    'Öffne in Tenshu Control die Einstellungen und wähle <strong>Dieses Gerät vergessen</strong>. Das Gerät verlässt deinen Realm, und Control leert seinen Speicher.',
    `Führe ${code('sudo apt remove tenshu-control')} aus. Das entfernt alle Tenshu-Apps mit.`,
    `Lösche den Ordner ${code('~/.tenshu')} in deinem Home-Ordner, um die übrigen Daten auf diesem PC zu entfernen.`,
  ],
  uninstallNote: `Um auch die Paketquelle nicht mehr zu nutzen, führe ${code(STOP_REPOSITORY)} aus. Das entfernt den Schlüssel und die Paketquelle mit.`,
  requirementsHeading: 'Voraussetzungen',
  requirements: ['Ubuntu 24.04 LTS oder Ubuntu 26.04 LTS mit dem standardmäßigen GNOME-Desktop.', 'Ein Administratorkonto (sudo), um die Paketquelle hinzuzufügen und zu installieren.'],
  requirementsArch: (archs) => `Ein 64-Bit-PC: ${archs}.`,
  archLabel: { amd64: 'Intel oder AMD (amd64)', arm64: 'Arm (arm64)' },
  allAppsHeading: 'Alle Tenshu-Apps für Linux',
  allAppsNotYet: 'noch nicht verfügbar',
  closing: `Funktioniert etwas nicht? Schreib uns an ${SUPPORT}.`,
  size: (b) => `${mb(b, ',')} MB`,
}

const fr: LinuxDownloadPage = {
  reviewed: false,
  title: (name) => `Installer Tenshu ${name} sous Linux`,
  description: (name) => `Installez Tenshu ${name} sous Ubuntu depuis le dépôt APT de Tenshu : ajoutez le dépôt, vérifiez sa clé et installez l’application.`,
  lede: 'Pour les PC sous Ubuntu 24.04 LTS ou Ubuntu 26.04 LTS. Installez l’application depuis un terminal.',
  earlyNote: 'Ceci est une première version pour Linux. Elle n’est ni dans App Center ni dans le Snap Store : les applications viennent du dépôt APT de Tenshu, que vous ajoutez une fois.',
  installs: (isControl, name) =>
    isControl
      ? 'Ceci installe Tenshu Control, qui garde vos clés et relie vos appareils. Toutes les autres applications Tenshu passent par lui.'
      : `Ceci installe Tenshu ${name} et Tenshu Control. Control garde vos clés et relie vos appareils ; toutes les applications Tenshu passent par lui.`,
  updates: 'Les deux viennent du dépôt APT de Tenshu, qui les tient ensuite à jour avec les mises à jour habituelles de votre système.',
  meta: (v) => `Version ${v} · Ubuntu 24.04 LTS ou 26.04 LTS`,
  sizes: (sizes, withControl) => (withControl ? `Téléchargement avec Control : ${sizes}` : `Téléchargement : ${sizes}`),
  sizeOn: (size, arch) => `${size} sur ${arch}`,
  notYet: 'Pas encore disponible. Les commandes apparaîtront ici dès que cette application sera publiée pour Linux.',
  sectionNotYet: 'Ceci apparaîtra ici dès que cette application sera publiée pour Linux.',
  installHeading: 'Installer',
  installIntro: 'Ouvrez un terminal, collez ces lignes et appuyez sur Entrée. Elles ajoutent le dépôt de Tenshu et sa clé, sans encore rien installer ; sudo demande votre mot de passe.',
  installStep: 'Si l’empreinte correspond, installez l’application :',
  installAgain: (command) => `Tenshu Control est déjà sur ce PC ? Le dépôt de Tenshu est alors déjà configuré, et ${command} suffit. Sinon, commencez ici.`,
  installAfter: (isControl, name) =>
    isControl
      ? 'Ouvrez ensuite Tenshu Control depuis vos applications. Il vous guide pour la configuration.'
      : `Ouvrez ensuite Tenshu Control depuis vos applications et configurez-le, si ce n’est pas déjà fait. Tenshu ${name} trouve Control de lui-même.`,
  keyHeading: 'Vérifier la clé',
  keyCheck: (command) => `Avant d’installer quoi que ce soit, vérifiez que la clé que vous venez d’enregistrer est bien la nôtre. Lancez ${command}.`,
  keyFingerprint: (f) => `Sous la ligne qui commence par pub, elle doit afficher cette empreinte : <code class="break-all" data-fingerprint>${f}</code>`,
  keyWrong: (command) => `Si elle en affiche une autre, arrêtez-vous là : supprimez la clé et la source avec ${command}, et écrivez-nous.`,
  keyMeaning: 'Ce que cela signifie : votre système n’installera les paquets du dépôt de Tenshu que s’ils sont signés par cette clé. La source nomme la clé : elle ne vaut donc que pour ce dépôt, pas pour tout le système, et ne peut garantir aucun paquet d’Ubuntu ni d’une autre source.',
  keyFiles: (k, s) => `Pour les prudents : ${code('sha256sum')} du fichier de clé doit donner <code class="break-all">${k}</code>, et celui du fichier source <code class="break-all">${s}</code>.`,
  updateHeading: 'Mettre à jour',
  update: [
    'Les mises à jour arrivent avec celles de votre système, dans le Gestionnaire de mises à jour ou avec sudo apt upgrade. Inutile de revenir ici.',
    'Control et toutes les applications Tenshu se mettent toujours à jour ensemble, vers la même version.',
  ],
  uninstallHeading: 'Désinstaller',
  uninstall: [
    'Dans Tenshu Control, ouvrez Settings (les réglages) et choisissez <strong>Forget this device</strong> (Oublier cet appareil). L’appareil quitte votre realm et Control vide son stockage.',
    `Lancez ${code('sudo apt remove tenshu-control')}. Cela supprime toutes les applications Tenshu avec lui.`,
    `Supprimez le dossier ${code('~/.tenshu')} de votre dossier personnel pour effacer ce qui reste de vos données sur ce PC.`,
  ],
  uninstallNote: `Pour ne plus utiliser le dépôt non plus, lancez ${code(STOP_REPOSITORY)}. Cela supprime aussi la clé et la source.`,
  requirementsHeading: 'Configuration requise',
  requirements: ['Ubuntu 24.04 LTS ou Ubuntu 26.04 LTS, avec le bureau GNOME standard.', 'Un compte administrateur (sudo), pour ajouter le dépôt et installer.'],
  requirementsArch: (archs) => `Un PC 64 bits : ${archs}.`,
  archLabel: { amd64: 'Intel ou AMD (amd64)', arm64: 'Arm (arm64)' },
  allAppsHeading: 'Toutes les applications Tenshu pour Linux',
  allAppsNotYet: 'pas encore disponible',
  closing: `Quelque chose ne fonctionne pas ? Écrivez-nous à ${SUPPORT}.`,
  size: (b) => `${mb(b, ',')} Mo`,
}

export const LINUX_DOWNLOAD: Record<string, LinuxDownloadPage> = { en, de, fr }

const escape = (text: string) =>
  text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;')

/**
 * The page body as HTML. The copy is trusted (written above); the release's strings were validated
 * by [loadLinuxRelease] and are escaped anyway. Every `<h2 id>` is bare, so generate.ts lists them in
 * the page's table of contents.
 */
export function linuxDownloadHtml(page: LinuxDownloadPage, app: LinuxApp, lang: string, release: LinuxRelease | null): string {
  const own = linuxPackagesOf(release, app)
  const released = own.length > 0 && release !== null
  const isControl = app === 'control'
  const name = NAMES[app]
  const list = new Intl.ListFormat(lang, { style: 'long', type: 'conjunction' })
  const control = linuxPackagesOf(release, 'control')
  const sizes = own.map((p) => {
    const bytes = p.bytes + (isControl ? 0 : (control.find((c) => c.architecture === p.architecture)?.bytes ?? 0))
    return page.sizeOn(page.size(bytes), p.architecture)
  })
  const card = released
    ? [
        '<section class="mt-8 rounded-2xl border border-line bg-surface p-6" aria-label="apt">',
        `<p data-apt="${app}">${escape(page.installs(isControl, name))} ${escape(page.updates)}</p>`,
        `<p class="mt-3 text-sm text-text-2">${escape(page.meta(release.version))}</p>`,
        `<p class="mt-2 text-sm text-text-2">${escape(page.sizes(list.format(sizes), !isControl))}</p>`,
        '</section>',
      ].join('\n')
    : `<section class="mt-8 rounded-2xl border border-dashed border-line p-6" aria-label="apt"><p class="text-text-2" data-apt-unavailable="${app}">${escape(page.notYet)}</p></section>`
  const allApps = LINUX_APPS.map((a) => {
    const link = a === app ? `<strong>Tenshu ${NAMES[a]}</strong>` : `<a href="${linuxDownloadUrl(a, lang)}">Tenshu ${NAMES[a]}</a>`
    return `<li>${link}${linuxAppReleased(release, a) ? '' : ` · ${escape(page.allAppsNotYet)}`}</li>`
  })
  const archs = own.map((p) => page.archLabel[p.architecture])
  return [
    `<p class="text-lg text-text-2">${escape(page.lede)}</p>`,
    `<p>${escape(page.earlyNote)}</p>`,
    card,
    `<h2 id="install">${escape(page.installHeading)}</h2>`,
    // ⚠ Only with a released package: the commands name real URLs and a real package.
    ...(released
      ? [
          // Control installed means the repository is set up (every app comes with Control, from this
          // repository only), so that reader skips everything below. ⚠ Not on Control's own page.
          ...(isControl
            ? []
            : [`<p class="rounded-2xl border border-line bg-surface p-4" data-install-again>${page.installAgain(code(`sudo apt install tenshu-${app}`))}</p>`]),
          `<p>${escape(page.installIntro)}</p>`,
          `<pre class="overflow-x-auto" data-repository-commands><code>${escape(linuxRepositoryCommands(release))}</code></pre>`,
          `<p>${page.keyCheck(code(SHOW_KEYS))}</p>`,
          `<p data-fingerprint-raw="${escape(release.keyring.fingerprint)}">${page.keyFingerprint(escape(release.keyring.fingerprint))}</p>`,
          `<p>${page.keyWrong(code(REMOVE_SOURCE))}</p>`,
          `<p>${escape(page.installStep)}</p>`,
          `<pre class="overflow-x-auto" data-install-commands><code>${escape(linuxInstallCommands(app))}</code></pre>`,
          `<p>${escape(page.installAfter(isControl, name))}</p>`,
        ]
      : [`<p data-commands-unavailable>${escape(page.sectionNotYet)}</p>`]),
    `<h2 id="key">${escape(page.keyHeading)}</h2>`,
    ...(released
      ? [
          `<p>${escape(page.keyMeaning)}</p>`,
          `<p>${page.keyFiles(release.keyring.sha256, release.sources.sha256)}</p>`,
        ]
      : [`<p>${escape(page.sectionNotYet)}</p>`]),
    `<h2 id="update">${escape(page.updateHeading)}</h2>`,
    ...page.update.map((p) => `<p>${escape(p)}</p>`),
    `<h2 id="uninstall">${escape(page.uninstallHeading)}</h2>`,
    '<ol>',
    ...page.uninstall.map((step) => `<li>${step}</li>`),
    '</ol>',
    `<p>${page.uninstallNote}</p>`,
    `<h2 id="requirements">${escape(page.requirementsHeading)}</h2>`,
    '<ul>',
    ...page.requirements.map((r) => `<li>${escape(r)}</li>`),
    ...(archs.length ? [`<li>${escape(page.requirementsArch(list.format(archs)))}</li>`] : []),
    '</ul>',
    `<h2 id="all-apps">${escape(page.allAppsHeading)}</h2>`,
    `<ul>${allApps.join('')}</ul>`,
    `<p>${page.closing}</p>`,
  ]
    .filter((line) => line !== '')
    .join('\n')
}
