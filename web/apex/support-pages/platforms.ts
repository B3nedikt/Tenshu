// Where each app can be had: the one table behind the app pages' platform switch
// (store-screenshot-stories.md §5a). A page shows Mac | Android | iOS | Windows | Linux | Web, and below the
// switch that platform's way to get the app. Everything the pages say about availability, including
// the "Every device" row, is derived from here, so it cannot drift per app and language again.
//
//   - ⚠ iOS stays `soon` until App Review lets the apps through: no page may name an App Store link
//     before one exists.
//   - ⚠ Windows goes through the Microsoft Store (desktop-windows-port.md D7). An app turns available
//     by setting `published: true` on its MICROSOFT_STORE row AFTER its listing is live. Control and
//     Drive are live (2026-12-06); the others follow in one go once the review process has proven itself.
//   - ⚠ Linux follows the committed `store/linux-release.json` ([Releases], read at build time): an app
//     is available there exactly when the release lists its package, and the button opens its download
//     page (linuxDownload.ts), which gives the APT commands. No Control note: the package depends on
//     `tenshu-control`, so apt installs it alongside.
//   - ⚠ `limited` is the web: every note in WEB_NOTES states what the browser version really lacks.
//     Re-check a note when that app's web version gains the feature.
//
// English is the source; German and French are translations nobody has read yet.
// No em dash in the copy (the maintainer's rule for public text).
import { linuxAppReleased, linuxDownloadNeutralUrl, type LinuxRelease } from './linuxDownload.ts'
import { macosDownloadNeutralUrl } from './macosDownload.ts'

/** The switch's platforms, in the order it shows them. */
export const PLATFORMS = ['macos', 'android', 'ios', 'windows', 'linux', 'web'] as const
export type AppPlatform = (typeof PLATFORMS)[number]

export const PLATFORM_APPS = ['control', 'drive', 'photos', 'calendar', 'contacts', 'fit'] as const
export type PlatformApp = (typeof PLATFORM_APPS)[number]

export type OfferChannel = 'macDownload' | 'googlePlay' | 'appStore' | 'microsoftStore' | 'linuxDownload' | 'browser'

/** The release manifests the build read (generate.ts): what decides a platform that ships per release. */
export interface Releases {
  readonly linux: LinuxRelease | null
}

export interface PlatformOffer {
  readonly platform: AppPlatform
  readonly channel: OfferChannel
  /** available = get it there today; limited = there, with less than the native app; soon = not yet. */
  readonly status: 'available' | 'limited' | 'soon'
  /** Null exactly when the status is `soon`: an app that is not there links nowhere. */
  readonly href: string | null
}

/**
 * Each app's Microsoft Store product. `storeId` null = not reserved yet; fill it in when Partner
 * Center reserves the name. ⚠ `published` is what makes a page link it.
 */
export const MICROSOFT_STORE: Record<PlatformApp, { readonly storeId: string | null; readonly published: boolean }> = {
  control: { storeId: '9N7HTCGVX8PV', published: true },
  drive: { storeId: '9NMC0PNRG2HH', published: true },
  photos: { storeId: '9NFXJLSK76WG', published: false },
  calendar: { storeId: '9NPQ42J9X7DS', published: false },
  contacts: { storeId: null, published: false },
  fit: { storeId: null, published: false },
}

/** The web app's route on the apex. A first-time visitor is taken to onboarding from there (SessionLayout). */
const WEB_ROUTE: Record<PlatformApp, string> = {
  control: '/control',
  drive: '/drive',
  photos: '/photos',
  calendar: '/calendar',
  contacts: '/contacts',
  fit: '/fit',
}

export function platformOffer(app: PlatformApp, platform: AppPlatform, releases: Releases): PlatformOffer {
  switch (platform) {
    case 'macos':
      return { platform, channel: 'macDownload', status: 'available', href: macosDownloadNeutralUrl(app) }
    case 'android':
      return { platform, channel: 'googlePlay', status: 'available', href: `https://play.google.com/store/apps/details?id=app.tenshu.${app}.android` }
    case 'ios':
      return { platform, channel: 'appStore', status: 'soon', href: null }
    case 'windows': {
      const { storeId, published } = MICROSOFT_STORE[app]
      return storeId && published
        ? { platform, channel: 'microsoftStore', status: 'available', href: `https://apps.microsoft.com/detail/${storeId}` }
        : { platform, channel: 'microsoftStore', status: 'soon', href: null }
    }
    case 'linux':
      return linuxAppReleased(releases.linux, app)
        ? { platform, channel: 'linuxDownload', status: 'available', href: linuxDownloadNeutralUrl(app) }
        : { platform, channel: 'linuxDownload', status: 'soon', href: null }
    case 'web':
      return { platform, channel: 'browser', status: 'limited', href: WEB_ROUTE[app] }
  }
}

/**
 * An app needs Control beside it on these platforms. ⚠ Not iOS: the first-party apps carry their runtime
 * there. Not Linux either: every package depends on `tenshu-control`, so apt installs it with the app.
 */
export const NEEDS_CONTROL: ReadonlySet<AppPlatform> = new Set(['macos', 'android', 'windows'])

export interface PlatformCopy {
  /** The switch's accessible name. */
  readonly switchLabel: string
  readonly names: Record<AppPlatform, string>
  /** The action under the switch, for a platform the app is on. */
  readonly get: Record<OfferChannel, string>
  /** The same, for a platform it is not on yet. */
  readonly soon: Record<OfferChannel, string>
  /** `{control}` is the link to Control's page for this platform. */
  readonly needsControl: string
  readonly controlName: string
  /** The closing section's heading; `{app}` is the app's name. */
  readonly getHeading: string
  readonly webNotes: Record<PlatformApp, string>
  /** The "Every device" row: `{today}` and `{soon}` are lists of platforms. */
  readonly everyDevice: string
  /** The row when nothing is left to come. */
  readonly everyDeviceAll: string
  /** The names in that row's sentence. */
  readonly listNames: Record<'macos' | 'android' | 'iphone' | 'ipad' | 'windows' | 'linux' | 'web', string>
}

export const PLATFORM_COPY: Record<string, PlatformCopy> = {
  en: {
    switchLabel: 'Choose your platform',
    names: { macos: 'Mac', android: 'Android', ios: 'iOS', windows: 'Windows', linux: 'Linux', web: 'Web' },
    get: {
      macDownload: 'Download for Mac',
      googlePlay: 'Get it on Google Play',
      appStore: 'Download on the App Store',
      microsoftStore: 'Get it from Microsoft',
      linuxDownload: 'Install on Linux',
      browser: 'Open in your browser',
    },
    soon: {
      macDownload: 'Coming soon for Mac',
      googlePlay: 'Coming soon to Google Play',
      appStore: 'Coming soon to the App Store',
      microsoftStore: 'Coming soon to the Microsoft Store',
      linuxDownload: 'Coming soon for Linux',
      browser: 'Coming soon to the web',
    },
    needsControl: 'Install {control} first: it holds your account and connects your apps.',
    controlName: 'Tenshu Control',
    getHeading: 'Get {app} for:',
    webNotes: {
      control: 'Manage your apps, data and devices in the browser. Automatic backup and synced folders need the native apps.',
      drive: 'Upload, preview and share in the browser. Automatic backup, synced folders and offline files need a native app.',
      photos: 'Browse, search by name or date, and use albums in the browser. Uploading, face grouping and search by content need a native app.',
      calendar: 'Plan in the browser. Reminders only ring in a native app, and subscribed calendars update through your other devices.',
      contacts: 'Invite, verify and merge in the browser. Importing your device’s address book needs a native app; .vcf files work here.',
      fit: 'See your history, routes and goals, and import GPX or TCX files in the browser. Recording and health-data imports need a native app.',
    },
    everyDevice: 'On {today} today. {soon} coming soon.',
    everyDeviceAll: 'On {today}.',
    listNames: { macos: 'Mac', android: 'Android', iphone: 'iPhone', ipad: 'iPad', windows: 'Windows', linux: 'Linux', web: 'the web' },
  },
  de: {
    switchLabel: 'Plattform wählen',
    names: { macos: 'Mac', android: 'Android', ios: 'iOS', windows: 'Windows', linux: 'Linux', web: 'Web' },
    get: {
      macDownload: 'Für Mac herunterladen',
      googlePlay: 'Jetzt bei Google Play',
      appStore: 'Im App Store laden',
      microsoftStore: 'Bei Microsoft herunterladen',
      linuxDownload: 'Unter Linux installieren',
      browser: 'Im Browser öffnen',
    },
    soon: {
      macDownload: 'Bald für Mac',
      googlePlay: 'Bald bei Google Play',
      appStore: 'Bald im App Store',
      microsoftStore: 'Bald im Microsoft Store',
      linuxDownload: 'Bald für Linux',
      browser: 'Bald im Web',
    },
    needsControl: 'Installiere zuerst {control}: Es verwaltet dein Konto und verbindet deine Apps.',
    controlName: 'Tenshu Control',
    getHeading: '{app} für:',
    webNotes: {
      control: 'Verwalte Apps, Daten und Geräte im Browser. Für automatische Sicherung und synchronisierte Ordner brauchst du die nativen Apps.',
      drive: 'Hochladen, ansehen und teilen im Browser. Automatische Sicherung, synchronisierte Ordner und Offline-Dateien brauchen eine native App.',
      photos: 'Stöbern, nach Name oder Datum suchen und Alben nutzen im Browser. Hochladen, Gesichter gruppieren und die Suche nach Bildinhalten brauchen eine native App.',
      calendar: 'Plane im Browser. Erinnerungen klingeln nur in einer nativen App, und abonnierte Kalender aktualisieren sich über deine anderen Geräte.',
      contacts: 'Einladen, verifizieren und zusammenführen im Browser. Das Adressbuch deines Geräts importierst du mit einer nativen App; .vcf-Dateien gehen auch hier.',
      fit: 'Sieh Verlauf, Routen und Ziele und importiere GPX- oder TCX-Dateien im Browser. Aufzeichnen und Gesundheitsdaten importieren brauchen eine native App.',
    },
    everyDevice: 'Heute auf {today}. {soon} folgen bald.',
    everyDeviceAll: 'Auf {today}.',
    listNames: { macos: 'Mac', android: 'Android', iphone: 'iPhone', ipad: 'iPad', windows: 'Windows', linux: 'Linux', web: 'im Web' },
  },
  fr: {
    switchLabel: 'Choisissez votre plateforme',
    names: { macos: 'Mac', android: 'Android', ios: 'iOS', windows: 'Windows', linux: 'Linux', web: 'Web' },
    get: {
      macDownload: 'Télécharger pour Mac',
      googlePlay: 'Disponible sur Google Play',
      appStore: 'Télécharger dans l’App Store',
      microsoftStore: 'Obtenir sur Microsoft',
      linuxDownload: 'Installer sous Linux',
      browser: 'Ouvrir dans le navigateur',
    },
    soon: {
      macDownload: 'Bientôt sur Mac',
      googlePlay: 'Bientôt sur Google Play',
      appStore: 'Bientôt dans l’App Store',
      microsoftStore: 'Bientôt sur le Microsoft Store',
      linuxDownload: 'Bientôt sur Linux',
      browser: 'Bientôt sur le web',
    },
    needsControl: 'Installez d’abord {control} : il gère votre compte et relie vos apps.',
    controlName: 'Tenshu Control',
    getHeading: '{app} pour :',
    webNotes: {
      control: 'Gérez vos apps, données et appareils dans le navigateur. La sauvegarde automatique et les dossiers synchronisés nécessitent les apps natives.',
      drive: 'Importez, prévisualisez et partagez dans le navigateur. La sauvegarde automatique, les dossiers synchronisés et les fichiers hors ligne demandent une app native.',
      photos: 'Parcourez, cherchez par nom ou date et utilisez vos albums dans le navigateur. L’import, le regroupement des visages et la recherche par contenu demandent une app native.',
      calendar: 'Planifiez dans le navigateur. Les rappels ne sonnent que dans une app native, et les calendriers abonnés se mettent à jour via vos autres appareils.',
      contacts: 'Invitez, vérifiez et fusionnez dans le navigateur. Importer le carnet d’adresses de l’appareil demande une app native ; les fichiers .vcf fonctionnent ici.',
      fit: 'Consultez historique, parcours et objectifs, et importez des fichiers GPX ou TCX dans le navigateur. L’enregistrement et l’import de données de santé demandent une app native.',
    },
    everyDevice: 'Aujourd’hui sur {today}. {soon} arrivent bientôt.',
    everyDeviceAll: 'Sur {today}.',
    listNames: { macos: 'Mac', android: 'Android', iphone: 'iPhone', ipad: 'iPad', windows: 'Windows', linux: 'Linux', web: 'le web' },
  },
}

/** The "Every device" row's sentence, from the table. */
export function everyDeviceLine(app: PlatformApp, lang: string, releases: Releases): string {
  const copy = PLATFORM_COPY[lang]!
  const list = new Intl.ListFormat(lang, { style: 'long', type: 'conjunction' })
  const named = (status: (s: PlatformOffer['status']) => boolean) =>
    PLATFORMS.filter((p) => status(platformOffer(app, p, releases).status)).flatMap((p) =>
      p === 'ios' ? [copy.listNames.iphone, copy.listNames.ipad] : [copy.listNames[p]],
    )
  const today = list.format(named((s) => s !== 'soon'))
  const soon = named((s) => s === 'soon')
  return soon.length ? copy.everyDevice.replace('{today}', today).replace('{soon}', list.format(soon)) : copy.everyDeviceAll.replace('{today}', today)
}
