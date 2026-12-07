// Each app's screenshot story (docs/proposals/store-screenshot-stories.md §3a): the frames, in order,
// with the caption the app page shows above each. The landing carousel shows the same frames bare.
//
//   - ⚠ A frame is listed only once it is published under `android/phonehero`, from the capture realm
//     the hero also shows. A story grows here as its remaining frames are captured.
//     Drive's 06-share-folder is the exception: it needs a second person, so it comes from throwaway realms on a
//     local relay (store-screenshot-stories.md §5f).
//   - ⚠ Control's story has no frame 1 ("Your apps and devices, in one place"): neither Home nor
//     the Apps screen shows that on any platform yet (store-screenshot-stories.md §5e). Its frames
//     come from throwaway realms on a local relay, never the capture realm: 02 is onboarding, 03
//     shows a real recovery phrase, 04 a real pairing code.
//   - The app page's iPhone page shows the same frames from the iPhone captures
//     (IOS_STORY_DEVICE), skipping any frame with no iPhone capture yet: a story caption must never
//     sit over a different screen.
//   - The app page's Mac page shows the same frames from the Mac window captures
//     (MAC_STORY_PLATFORM / MAC_STORY_DEVICE), skipping any frame with no Mac capture yet.
//   - The app page's Web page shows them from the browser captures (WEB_STORY_PLATFORM /
//     WEB_STORY_DEVICE, store-screenshot-stories.md §5g), skipping any frame the browser does not ship.
//
// English and German are §3a's. French is a translation nobody has read yet.
// No em dash in the copy (the maintainer's rule for public text).

/** The capture set every story frame comes from. */
export const STORY_DEVICE = 'phonehero'

/**
 * Where the same frames' iPhone captures are: `ios/iphonehero/<lang>/NN-screen`, 1320 × 2868, from the
 * capture realm (store-screenshot-stories.md §5d). The app page's iPhone page shows them.
 */
export const IOS_STORY_DEVICE = 'iphonehero'

/**
 * Where the same frames' Mac captures are: `desktop/macoslanding/<lang>/NN-screen`, 2560 × 1600
 * window captures with the title bar. The app page's Mac page shows them (generate.ts buildAppPages).
 */
export const MAC_STORY_PLATFORM = 'desktop'
export const MAC_STORY_DEVICE = 'macoslanding'

/**
 * Where the same frames' Linux captures are: `desktop/linuxlanding/<lang>/NN-screen`, 2560 × 1600 GNOME
 * window captures with the title bar, from the Lima VM (store-screenshots.md §10). The app page's Linux
 * page shows them, as the Mac page shows the Mac's.
 */
export const LINUX_STORY_DEVICE = 'linuxlanding'

/**
 * Where the same frames' browser captures are: `web/webhero/<lang>/NN-screen`, 2560 × 1600, the web
 * app's page at 1280 × 800 CSS px and 2x, without the browser's chrome, drawn as a plain window like
 * the Mac captures (appCarousel.css). The app page's Web page shows them (generate.ts buildAppPages).
 */
export const WEB_STORY_PLATFORM = 'web'
export const WEB_STORY_DEVICE = 'webhero'

export interface StoryFrame {
  /** The manifest's screen id, `NN-name`. */
  readonly screen: string
  readonly captions: { readonly en: string; readonly de: string; readonly fr: string }
}

export const STORIES: Readonly<Record<string, readonly StoryFrame[]>> = {
  control: [
    { screen: '02-protected', captions: { en: 'Only your devices hold the keys', de: 'Nur deine Geräte haben die Schlüssel', fr: 'Seuls vos appareils détiennent les clés' } },
    { screen: '03-recovery', captions: { en: '24 words bring your account back', de: '24 Wörter holen dein Konto zurück', fr: '24 mots pour retrouver votre compte' } },
    { screen: '04-add-device', captions: { en: 'Add a device with a code', de: 'Füge ein Gerät per Code hinzu', fr: 'Ajoutez un appareil avec un code' } },
    { screen: '05-storage', captions: { en: 'Sync free up to 5 GB', de: 'Bis 5 GB kostenlos synchronisieren', fr: 'Synchronisez gratuitement jusqu’à 5 Go' } },
  ],
  drive: [
    { screen: '01-files', captions: { en: 'Your files, readable only by you', de: 'Deine Dateien, lesbar nur für dich', fr: 'Vos fichiers, lisibles par vous seul' } },
    { screen: '03-backup', captions: { en: 'Backs up on its own', de: 'Sichert sich von selbst', fr: 'Sauvegarde automatique' } },
    { screen: '04-share-link', captions: { en: 'A share link our server can’t open', de: 'Ein Link, den unser Server nicht öffnen kann', fr: 'Un lien de partage que notre serveur ne peut pas ouvrir' } },
    // The owner's Share screen (store-screenshot-stories.md §5f).
    { screen: '06-share-folder', captions: { en: 'Shared folders, end-to-end encrypted', de: 'Geteilte Ordner, Ende-zu-Ende-verschlüsselt', fr: 'Dossiers partagés, chiffrés de bout en bout' } },
    { screen: '05-viewer', captions: { en: 'Open photos, PDFs and videos', de: 'Öffne Fotos, PDFs und Videos', fr: 'Ouvrez photos, PDF et vidéos' } },
  ],
  photos: [
    { screen: '01-library', captions: { en: 'Your photos, readable only by you', de: 'Deine Fotos, lesbar nur für dich', fr: 'Vos photos, lisibles par vous seul' } },
    { screen: '02-people', captions: { en: 'People and pets, recognised on your device', de: 'Personen und Tiere, erkannt auf deinem Gerät', fr: 'Personnes et animaux, reconnus sur votre appareil' } },
    { screen: '03-search', captions: { en: 'Search what’s in your photos, on your device', de: 'Suche nach Bildinhalten, direkt auf dem Gerät', fr: 'Cherchez dans le contenu de vos photos, sur votre appareil' } },
    { screen: '04-editor', captions: { en: 'Crop, adjust and add filters', de: 'Zuschneiden, anpassen, Filter wählen', fr: 'Recadrez, ajustez, ajoutez des filtres' } },
    { screen: '05-duplicates', captions: { en: 'Clear out duplicates', de: 'Räume Duplikate auf', fr: 'Éliminez les doublons' } },
  ],
  calendar: [
    { screen: '01-month', captions: { en: 'Your schedule, readable only by you', de: 'Dein Kalender, lesbar nur für dich', fr: 'Votre agenda, lisible par vous seul' } },
    { screen: '02-calendars', captions: { en: 'Holidays and team calendars, kept up to date', de: 'Feiertage und Teamkalender, immer aktuell', fr: 'Jours fériés et agendas d’équipe, toujours à jour' } },
    { screen: '04-import', captions: { en: 'Bring your calendar with you', de: 'Nimm deinen Kalender mit', fr: 'Emportez votre agenda avec vous' } },
  ],
  contacts: [
    { screen: '01-contacts', captions: { en: 'Your contacts, readable only by you', de: 'Deine Kontakte, lesbar nur für dich', fr: 'Vos contacts, lisibles par vous seul' } },
    { screen: '02-invite', captions: { en: 'No directory: you choose who finds you', de: 'Kein Verzeichnis: Du entscheidest, wer dich findet', fr: 'Pas d’annuaire : vous choisissez qui vous trouve' } },
    { screen: '03-verify', captions: { en: 'Check it’s really them', de: 'Prüfe, ob es wirklich die Person ist', fr: 'Vérifiez que c’est bien la bonne personne' } },
    { screen: '04-import', captions: { en: 'Bring your contacts with you', de: 'Nimm deine Kontakte mit', fr: 'Emportez vos contacts avec vous' } },
    { screen: '05-duplicates', captions: { en: 'Find and merge duplicates', de: 'Finde und vereine Duplikate', fr: 'Trouvez et fusionnez les doublons' } },
  ],
  fit: [
    { screen: '01-home', captions: { en: 'Your activity, readable only by you', de: 'Deine Aktivität, lesbar nur für dich', fr: 'Votre activité, lisible par vous seul' } },
    { screen: '03-workout', captions: { en: 'Route, pace and heart rate', de: 'Route, Tempo und Herzfrequenz', fr: 'Parcours, allure et fréquence cardiaque' } },
    { screen: '04-sleep', captions: { en: 'See how you slept', de: 'Sieh, wie du geschlafen hast', fr: 'Voyez comment vous avez dormi' } },
  ],
}
