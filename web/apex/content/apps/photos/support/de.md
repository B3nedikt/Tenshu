---
# Tenshu Photos support, German — a translation of en.md (store-presence-and-support-pages.md §4).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# ⚖️ The privacy section follows the English one, which is under counsel review: any change counsel
# makes there must be carried over here.
# App labels: as the German apps show them. On iOS, photos-ios Localizable.xcstrings localizes the
# tabs (**Mediathek**, **Sammlungen**, **Suche**) and the menus (Zum Album hinzufügen, In den
# Papierkorb legen, Mehr, Info, Albumoptionen, Speicher verwalten, Einrichten); the rest of the iOS
# app and almost all of Android Photos (photos-shared-ui values-de holds only the Control walls)
# still show English: those labels stay in English, in bold, with a German gloss in parentheses on
# first use — the Android storage banner (ui-core RealmStorageStrip) included. Control's labels as on Contacts' German page. ⚠ The iOS screenshots are English
# captures, so their alt texts name the English labels.
app: photos
name: Tenshu Photos
lang: de
reviewed: false
title: Tenshu Photos – Support
description: Hilfe zu Tenshu Photos auf {platform}: wie du loslegst, wie deine Fotos privat bleiben, Antworten auf häufige Probleme und wie du den Support erreichst.
platforms: ios, android, windows
defaultPlatform: ios
---

## Erste Schritte {#get-started}

Tenshu Photos zeigt deine Fotos und Videos in einer Mediathek, auf jedem deiner Geräte gleich.
Tenshu Drive sichert deine Fotos, und Photos zeigt, was gesichert wurde, von diesem Gerät und von
deinen anderen. Photos arbeitet mit Tenshu Control
zusammen, das deine Schlüssel verwahrt und deine Geräte verbindet. Richte zuerst Control ein.

::: ios
Auf dem iPhone und iPad sichert Tenshu Drive deine Fotos, wenn es installiert ist. Ohne Drive kann Photos sie selbst sichern: **Einstellungen** → **Sicherung**.

1. **Installiere Tenshu Control** aus dem App Store und öffne es.
   ![Willkommensbildschirm von Tenshu Control auf dem iPhone, mit den Schaltflächen „Start fresh on this device“, „I have Tenshu on another device“ und „Recover from a recovery phrase“](shot:control/01-welcome)
2. **Richte Control ein.** Tippe auf **Start fresh on this device** (Auf diesem Gerät neu
   beginnen) und dann auf **Continue** (Weiter). Schreib deine Wiederherstellungsphrase auf und
   bewahre sie an einem sicheren Ort auf. Tippe dann auf **Turn on sync** (Sync einschalten) und
   gib deine E-Mail-Adresse ein, um einen Speicherplan zu erhalten. Ohne Plan bleiben deine
   Daten auf diesem iPhone. Nutzt du Tenshu schon auf einem anderen Gerät, tippe stattdessen auf
   **I have Tenshu on another device** (Ich habe Tenshu auf einem anderen Gerät), damit deine
   Fotos dieses iPhone erreichen.
   ![Tenshu Control mit „You're set up“ (Alles eingerichtet) und einem Link „Turn on sync“ über den 24 Wörtern der Wiederherstellungsphrase](shot:control/03-recovery-phrase)
3. **Sichere deine Fotos mit Tenshu Drive.** Damit Fotos von diesem iPhone in deine Mediathek
   kommen, installiere Tenshu Drive aus dem App Store und sichere deine Fotos dort. Drive fragt
   nach Zugriff auf deine Fotomediathek. Ohne Drive schaltest du stattdessen in den
   **Einstellungen** von Photos **Meine Fotos sichern** ein: Erst dann fragt Photos nach Zugriff. Sind deine Fotos schon von einem
   anderen Gerät gesichert, kannst du diesen Schritt überspringen.
4. **Installiere Tenshu Photos** aus dem App Store und öffne es. Photos findet Control von
   selbst. Wenn es dich bittet, Tenshu Control einzurichten, schließe zuerst Schritt 2 ab. Photos
   öffnet sich mit dem Tab **Mediathek**. Dort steht **No Photos Yet** (Noch keine Fotos), bis
   deine gesicherten Fotos ankommen.
   ![Die Mediathek von Tenshu Photos auf dem iPhone: ein Mosaik aus Fotos, nach Tagen gruppiert](shot:01-library)
5. **Stöbere in deiner Mediathek.** Die Schaltfläche oben in der **Mediathek** ändert die
   Gruppierung: ein Mosaik oder nach Tag, Monat oder Jahr. Zieh den Scrubber am Rand, um durch
   die Jahre zu springen.
   ![Die Mediathek von Tenshu Photos, nach Monaten gruppiert](shot:05-months)
6. **Öffne ein Foto.** Tippe darauf, um es im Vollbild zu sehen. Zieh es mit zwei Fingern auf, um
   zu zoomen, und wische zum nächsten. Tippe auf das Herz, um es zu deinen **Favourites**
   (Favoriten) hinzuzufügen. Unter **Mehr** zeigt **Info** sein Datum, Details und Alben, und du
   kannst es **Zum Album hinzufügen** oder **In den Papierkorb legen**.
   ![Ein Foto im Vollbild in Tenshu Photos, mit dem Herz als Favorit markiert](shot:04-viewer)
7. **Lege Alben an.** Öffne **Sammlungen** und tippe auf **New album** (Neues Album). Um Fotos
   hinzuzufügen, halte in der **Mediathek** eines gedrückt, tippe die anderen an, die du willst,
   und tippe auf **Zum Album hinzufügen**. In einem Album benennt die Schaltfläche
   **Albumoptionen** es um oder löscht es. Wenn du ein Album löschst, bleiben seine Fotos erhalten.
   ![Ein Album in Tenshu Photos, mit seinen Fotos in einem Raster](shot:03-album)
8. **Finde Duplikate und leere den Papierkorb.** In **Sammlungen** findest du auch deine
   **Favourites**, deine Jahre, **Duplicates** (Duplikate) und den **Trash** (Papierkorb).
   **Duplicates** findet exakte Kopien desselben Fotos. Über jedem
   Satz steht **N identical copies — tap the one to keep** (N identische Kopien – tippe auf die,
   die bleiben soll): Tippe auf diese Kopie und bestätige **Move the other copies to the trash?**
   (Die anderen Kopien in den Papierkorb legen?) mit **Move to Trash**. Ist der Schalter **Delete
   permanently** (Endgültig löschen) an, werden die anderen Kopien stattdessen endgültig gelöscht
   (**Delete for Good**). Im **Trash** kannst du ein Foto
   wiederherstellen, endgültig löschen oder den ganzen Papierkorb leeren.
   ![Sammlungen in Tenshu Photos: Favoriten, Duplikate, Alben mit ihren Titelbildern, die Jahre und der Papierkorb](shot:02-collections)
9. **Suche.** Tippe auf **Suche** und gib einen Teil eines Dateinamens ein, etwa `IMG_74`.
10. **Gruppiere Fotos nach Personen (optional).** Ab iOS 26 kann Photos die Personen in deinen
    Fotos unter **Sammlungen** → **Personen & Haustiere** zeigen. Das ist aus, bis du es
    einschaltest: Öffne in Photos **Einstellungen** → **Modelle**, lade das Gesichtsmodell
    herunter, öffne **Fotos nach Personen gruppieren** und schalte es für dieses iPhone ein.
    Personen erscheinen, nachdem Photos deine Fotos durchgesehen hat. Das tut es, wenn das iPhone
    nicht benutzt wird und lädt, oder sofort, wenn du auf **Jetzt indexieren** tippst. Um einen
    Namen zu korrigieren, öffne die Person und tippe auf **Umbenennen**.
:::

::: android
1. **Installiere Tenshu Control** aus Google Play und öffne es.
   ![Willkommensbildschirm von Tenshu Control auf Android, mit den Schaltflächen „Auf diesem Gerät neu beginnen“, „Ich habe Tenshu auf einem anderen Gerät“ und „Mit Wiederherstellungsphrase wiederherstellen“](shot:control/01-welcome)
2. **Richte Control ein.** Tippe auf **Auf diesem Gerät neu beginnen** und dann auf **Weiter**.
   Tippe unter **Alles eingerichtet** auf **Sync einschalten** und gib deine E-Mail-Adresse ein,
   um den kostenlosen Speicherplan zu erhalten, damit deine Fotos deine anderen Geräte erreichen
   können. Tippe dann auf **Weiter**. Ohne Plan bleiben deine Daten auf diesem Telefon; einen Plan
   kannst du später unter **Dienste** wählen. Schreib deine Wiederherstellungsphrase unter
   **Einstellungen** → **Kontowiederherstellung einrichten** auf und bewahre sie an einem sicheren
   Ort auf.
   ![Bildschirm „Plan wählen“ von Tenshu Control mit dem Plan Free](shot:control/10-services)
3. **Sichere deine Fotos mit Tenshu Drive.** Damit Fotos von diesem Telefon in deine Mediathek
   kommen, installiere Tenshu Drive aus Google Play und richte dort die Sicherung ein. Sind deine
   Fotos schon von einem anderen Gerät gesichert, kannst du diesen Schritt überspringen.
4. **Installiere Tenshu Photos** aus Google Play und öffne es. Photos verbindet sich von selbst mit
   Control. Wenn es **Tenshu Control einrichten** anzeigt, schließe zuerst Schritt 2 ab. Photos
   öffnet sich mit **Photos**, deiner Mediathek.
5. **Stöbere in deiner Mediathek.** Die Schaltfläche oben ändert die Gruppierung: ein Mosaik oder
   nach Tag, Monat oder Jahr. Zieh den Scrubber am Rand, um durch die Jahre zu springen. Tippe auf
   ein Foto, um es im Vollbild zu sehen, zieh es mit zwei Fingern auf, um zu zoomen, und wische
   zum nächsten. Tippe auf den Stern, um es zum Favoriten zu machen.
6. **Lege Alben an.** Öffne **Collections** (Sammlungen) und tippe auf **New album** (Neues
   Album). Um Fotos hinzuzufügen, halte in deiner Mediathek eines gedrückt, tippe die anderen an,
   die du willst, und tippe auf das Symbol **+** (**Add to album**, Zum Album hinzufügen). Das
   Papierkorb-Symbol legt sie in den Papierkorb. In einem Foto bietet **More** (Mehr) dieselben
   beiden.
7. **Finde Duplikate und leere den Papierkorb.** In **Collections** findest du auch deine
   Favoriten, deine Jahre, **Duplicates** (Duplikate) und den **Trash** (Papierkorb).
   **Duplicates** findet exakte Kopien desselben Fotos. Über jedem
   Satz steht **N identical copies — tap the one to keep** (N identische Kopien – tippe auf die,
   die bleiben soll): Tippe auf diese Kopie und bestätige **Move the other copies to the trash?**
   (Die anderen Kopien in den Papierkorb legen?) mit **Move to Trash**. Ist der Schalter **Delete
   permanently** (Endgültig löschen) an, werden die anderen Kopien stattdessen endgültig gelöscht
   (**Delete for Good**). Im **Trash**, den auch **Settings**
   (Einstellungen) öffnet, kannst du ein Foto wiederherstellen, endgültig löschen oder den ganzen
   Papierkorb leeren.
8. **Suche.** Tippe oben in deiner Mediathek auf die Lupe und gib einen Teil eines Dateinamens ein.
9. **Sichere aus Photos, und sieh, was gesichert wird.** Sobald dieses Telefon mindestens einen
   Ordner sichert, listet **Settings** sie unter **Backed up from this device** (Von diesem Gerät
   gesichert), mit dem, was jeder gerade tut. Schaltest du einen aus, wird er nicht mehr gesichert.
   Darunter:
   - **Back up a folder** (Einen Ordner sichern) listet die Fotoordner dieses Telefons. Einen
     Ordner, den du einschaltest, sichert Photos oder Drive, je nachdem, welche App läuft: Die
     beiden teilen sich eine Sicherung. Photos fragt selbst nicht nach Zugriff auf deine Fotos.
     Ist die Liste leer, erlaube ihn in den **Einstellungen** deines Telefons → **Apps** →
     **Photos** → **Berechtigungen** → **Fotos und Videos**.
   - **Skip photos already in Tenshu** (Fotos überspringen, die schon in Tenshu sind) lädt kein
     Foto hoch, dessen exakte Kopie schon gespeichert ist, auch nicht von einem anderen Gerät.
   - **Play videos in the grid** (Videos im Raster abspielen) lässt Videos in deiner Mediathek
     stumm abspielen, eines nach dem anderen.

   Wird von diesem Telefon noch nichts gesichert, zeigt **Settings** keine Ordner und sagt,
   dass du die Sicherung in Tenshu Drive einrichten sollst.
10. **Gruppiere Fotos nach Personen (optional).** Auf Android kann Photos die Personen in deinen
    Fotos unter **Collections** → **People** (Personen) zeigen. Das ist aus, bis du es
    einschaltest: Öffne in Tenshu Control **Einstellungen** → **Models** (Modelle), lade die
    Gesichtsmodelle herunter und schalte **Group photos by people** (Fotos nach Personen
    gruppieren) für **This device** (Dieses Gerät) ein. Personen erscheinen, nachdem das Telefon
    deine Fotos durchgesehen hat; das tut es, wenn es nicht benutzt wird und lädt.
:::

::: windows
Unter Windows zeigt Photos die Fotos in deiner Tenshu-Mediathek. Tenshu Drive fügt Fotos von
diesem PC hinzu.

1. **Installiere Tenshu Control** aus dem Microsoft Store und öffne es. Control lebt im
   Infobereich der Taskleiste, neben der Uhr.
   ![Willkommensfenster von Tenshu Control unter Windows, mit den Schaltflächen „Auf diesem Gerät neu beginnen“, „Ich habe Tenshu auf einem anderen Gerät“ und „Mit Wiederherstellungsphrase wiederherstellen“](shot:control/01-welcome)
2. **Richte Control ein.** Klicke auf **Auf diesem Gerät neu beginnen**. Öffne dann **Dienste**
   und wähle einen Speicherplan, damit deine Fotos deine anderen Geräte erreichen können. Ohne
   Plan bleiben deine Fotos auf diesem PC. Schreib deine Wiederherstellungsphrase auf, wenn
   Control sie anzeigt, und bewahre sie an einem sicheren Ort auf. Nutzt du Tenshu schon auf
   einem anderen Gerät, wähle stattdessen **Ich habe Tenshu auf einem anderen Gerät**, damit
   deine Fotos diesen PC erreichen.
   ![Bildschirm „Dienste“ von Tenshu Control mit den Plänen Free, Basic und Premium](shot:control/10-services)
3. **Füge Fotos mit Tenshu Drive hinzu.** Damit Fotos von diesem PC in deine Mediathek kommen,
   installiere Tenshu Drive aus dem Microsoft Store und lade sie dort hoch. Sind deine Fotos schon
   von einem anderen Gerät gesichert, kannst du diesen Schritt überspringen.
4. **Installiere Tenshu Photos** aus dem Microsoft Store und öffne es. Photos verbindet sich von
   selbst mit Control. Wenn es **Set up Tenshu Control** (Tenshu Control einrichten) anzeigt,
   schließe zuerst Schritt 2 ab. Photos öffnet sich mit **Photos**, deiner Mediathek.
   ![Die Mediathek von Tenshu Photos unter Windows: ein Mosaik aus Fotos, nach Tag gruppiert](shot:01-library)
5. **Stöbere in deiner Mediathek.** Die Schaltfläche oben ändert die Gruppierung: ein Mosaik oder
   nach Tag, Monat oder Jahr. Zieh den Scrubber am Rand, um durch die Jahre zu springen. Klicke
   auf ein Foto, um es groß zu sehen, zoome hinein und wechsle zum nächsten. Unter **More** (Mehr)
   zeigt **About** (Info) sein Datum, seine Details und seine Alben.
6. **Lege Alben und Favoriten an.** Klicke in einem Foto auf den Stern, um es zum Favoriten zu
   machen. Öffne **Collections** (Sammlungen) und klicke auf **New album** (Neues Album). In einem
   Foto legt **Add to** (Hinzufügen) es in ein Album, und **Bin** (Papierkorb) legt es in den
   Papierkorb.
7. **Sieh deine Fotos nach Orten.** Nutzt du Tenshu Timeline, zeigt **Places** (Orte) in
   **Collections** deine Fotos nach den Orten, an denen du warst.
8. **Bearbeite ein Foto.** Klicke in einem Foto auf **Edit** (Bearbeiten). **Crop** (Zuschneiden)
   schneidet zu, dreht und richtet aus, **Adjust** (Anpassen) ändert Licht und Farbe, **Filters**
   (Filter) gibt ihm einen Look, und **Markup** (Markieren) zeichnet darauf, fügt Text hinzu oder
   schwärzt, was du verbergen willst. **Save** (Sichern) behält dein Original: **Revert to
   original** (Original wiederherstellen) im Foto holt es zurück. **Save as copy** (Als Kopie
   sichern) unter **More options** (Weitere Optionen) legt stattdessen ein neues Foto an.
9. **Finde Duplikate und leere den Papierkorb.** In **Collections** findest du auch deine
   Favoriten, deine Jahre, **Duplicates** (Duplikate) und den **Trash** (Papierkorb).
   **Duplicates** findet exakte Kopien desselben Fotos. Über jedem Satz steht **N identical
   copies. Choose the one to keep.** (N identische Kopien. Wähle die, die bleiben soll.): Klicke
   auf diese Kopie und bestätige **Move the other copies to the trash?** (Die anderen Kopien in
   den Papierkorb legen?) mit **Move to Trash**. Im **Trash** kannst du ein Foto wiederherstellen,
   endgültig löschen oder den ganzen Papierkorb leeren.
10. **Suche.** Klicke oben in deiner Mediathek auf **Search** (Suche) und gib einen Teil eines
    Dateinamens ein. Um nach dem zu suchen, was auf deinen Fotos ist, etwa `Strand` oder `Hund`,
    öffne Tenshu Control, gehe zu **Einstellungen** → **Models** (Modelle), lade das Modell
    herunter und schalte **Search photos by description** (Fotos nach Beschreibung suchen) ein.
    Die Suche läuft dann auf diesem PC.
11. **Gruppiere Fotos nach Personen und Haustieren (optional).** Photos kann die Personen in
    deinen Fotos unter **Collections** → **People** (Personen) zeigen. Das ist aus, bis du es
    einschaltest: Öffne in Tenshu Control **Einstellungen** → **Models** (Modelle), lade die
    Gesichtsmodelle herunter und schalte **Group photos by people** (Fotos nach Personen
    gruppieren) für diesen PC ein. Um auch deine Haustiere zu gruppieren, lade im selben
    Bildschirm die Haustiermodelle herunter und schalte **Recognise your pets** (Erkenne deine
    Haustiere) ein; **Collections** zeigt dann
    **People & pets** (Personen & Haustiere). Personen erscheinen, nachdem dieser PC deine Fotos
    durchgesehen hat: Klicke im selben Bildschirm auf **Index now** (Jetzt indexieren), um sofort
    zu beginnen, und lass Control laufen.

**HEIC-Fotos**, etwa die von einem iPhone, öffnen sich unter Windows mit zwei Erweiterungen aus
dem Microsoft Store: der kostenlosen **HEIF-Bilderweiterung** und den
**HEVC-Videoerweiterungen**, die auf manchen PCs kostenpflichtig sind. Viele PCs haben beide
schon. Mit beiden bekommen HEIC-Fotos ein Vorschaubild, öffnen sich in der Ansicht und werden
für die Suche und **People** durchgesehen. Fehlt eine, sagt Photos **Dieses Format kann auf
diesem PC nicht geöffnet werden**, nennt die Erweiterung, die du installieren sollst, und bietet
**Microsoft Store öffnen** an.

**RAW-Fotos** aus einer Kamera öffnen sich unter Windows mit der kostenlosen
**Rohbilderweiterung** (Raw Image Extension) von Microsoft aus dem Microsoft Store. Mit ihr
bekommen RAW-Fotos, die du auf diesem PC hinzufügst, ein Vorschaubild, öffnen sich in der
Ansicht und werden für die Suche und **People** durchgesehen. Fehlt sie, sagt Photos **Dieses
Format kann auf diesem PC nicht geöffnet werden**, nennt die Erweiterung und bietet **Microsoft
Store öffnen** an.

**Unter Windows noch nicht:** Videos zeigen kein Vorschaubild und spielen nicht im Raster ab.
:::

## Wie Tenshu Photos deine Fotos privat hält {#privacy}

- **Deine Fotos werden auf deinem Gerät verschlüsselt, bevor sie hochgeladen werden.** Die Server
  von Tenshu speichern nur verschlüsselte Daten und haben nicht die Schlüssel, um sie zu lesen.
  Nur deine eigenen Geräte können deine Fotos lesen. Auch deine Alben und Favoriten sind
  verschlüsselt. Einige Fakten, die der Server zum Synchronisieren braucht, sieht er trotzdem: wie
  viel du speicherst, wie viele Geräte du hast und wann sie synchronisieren.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Invariante I1, Assets A5 (Nutzerdaten) und A6 (Metadaten), T-T-07}
  {source: AGENTS.md | House Rule 1: Das Relay sieht nur Chiffretext}
- **Photos hat keine Werbung und keine Analyse-Tools.**
  {source: store/photos/privacy-label.md | Datenschutzangaben von Photos: kein Tracking, kein Werbe- oder Analyse-SDK}
  {source: ios/photos-ios/Resources/PrivacyInfo.xcprivacy | Datenschutz-Manifest von Photos für iOS: kein Tracking, nichts erhoben}
- **Ohne Speicherplan bleiben deine Fotos auf diesem Gerät.** Deine Fotos gehen erst an die
  Server von Tenshu, verschlüsselt, wenn du die Synchronisierung einschaltest.
  {source: docs/adr/0019-storage-capacity-gating.md | ADR 0019, Speicherkapazität: ohne Abo kein Relay-Verkehr}

::: ios
- **Photos liest die Fotomediathek auf deinem Gerät erst, nachdem du die Sicherung eingeschaltet hast.**
  Bis dahin sieht es nur die Fotos, die du auswählst. Ist Tenshu Drive installiert, sichert Drive,
  und Photos liest die Fotomediathek nicht.
  {source: ios/photos-ios/Sources/PhotoBackup.swift | Der Schalter der Sicherung ist die einzige Stelle, an der Photos nach der Fotomediathek fragt}
  {source: store/photos/privacy-label.md | „Photos liest die Fotomediathek erst, nachdem der Nutzer Einstellungen → Sicherung einschaltet“}
- **Das Gruppieren nach Personen geschieht auf deinem iPhone, und erst, wenn du es einschaltest.**
  Photos findet und vergleicht die Gesichter auf dem Gerät, mit Apples Vision und einem
  Gesichtsmodell, das es von Tenshu lädt. Was es über ein Gesicht lernt, verlässt dein iPhone nie.
  Die Namen, die du Personen gibst, liegen in deiner verschlüsselten Mediathek, wie deine Alben.
  {source: docs/sync/threat-model.md | Bedrohungsmodell A40: Gesichtsmerkmale bleiben auf dem Gerät; Namen von Personen sind verschlüsselte Realm-Daten}
  {source: docs/proposals/ios-face-grouping.md | Gesichter auf iOS: Apple Vision und AuraFace auf Core ML, Zustimmung mit zwei Schaltern}
:::

::: android
- **Auf Android kann Photos selbst das Internet nicht nutzen.** Deine Fotos erreichen deine
  anderen Geräte über Tenshu Control, verschlüsselt. Erlaubst du Photos, deine Fotos und Videos
  zu sehen, nutzt es das nur, um die Ordner dieses Telefons für **Back up a folder** aufzulisten,
  und sichert nur die Ordner, die du einschaltest.
  {source: apps/photos/photos-android/src/main/AndroidManifest.xml | Android-Manifest: Die Berechtigung INTERNET ist entfernt; READ_MEDIA_IMAGES und READ_MEDIA_VIDEO, um die Ordner des Telefons aufzulisten}
  {source: apps/photos/photos-shared-ui/src/commonMain/kotlin/app/tenshu/photos/ui/screens/settings/SettingsScreen.kt | Einstellungen: Einen Ordner sichern, eine mit Drive geteilte Sicherung}
- **Das Gruppieren nach Personen geschieht auf deinem Telefon, und erst, wenn du es
  einschaltest.** Tenshu Control findet die Gesichter auf dem Telefon. Die dafür verwendete
  Bibliothek MediaPipe sendet nichts an Google oder sonst jemanden. Die Gruppen liegen in deiner
  verschlüsselten Mediathek, wie deine Alben.
  {source: docs/proposals/inference-service.md | Inferenzdienst: Modelle auf dem Gerät, Zustimmung mit zwei Schaltern, ohne Antwort gilt Nein}
  {source: apps/control/control/src/main/AndroidManifest.xml | Android-Manifest von Control: Das Upload-Backend von Googles datatransport ist entfernt}
:::

::: windows
- **Die Suche nach dem, was auf deinen Fotos ist, geschieht auf deinem PC, und erst, wenn du sie
  einschaltest.** Das Modell wird einmal heruntergeladen, und Tenshu Control führt es auf diesem
  PC aus. Deine Fotos werden nie zur Analyse an einen Server geschickt.
  {source: docs/proposals/inference-service.md | Inferenzdienst: Modelle auf dem Gerät, Zustimmung mit zwei Schaltern, ohne Antwort gilt Nein}
  {source: store/photos/windows/en-US/description.txt | Microsoft-Store-Eintrag von Photos: Die KI-Funktionen laufen auf dem Gerät}
- **Das Gruppieren nach Personen und Haustieren geschieht auf deinem PC, und erst, wenn du es
  einschaltest.** Tenshu Control findet die Gesichter und deine Katzen und Hunde auf diesem PC.
  Was es über ein Gesicht oder ein Haustier lernt, verlässt deinen PC nie. Nur die Namen, die du
  ihnen gibst, werden synchronisiert, verschlüsselt in deiner Mediathek wie deine Alben.
  {source: docs/sync/threat-model.md | Bedrohungsmodell A40: Gesichtsmerkmale bleiben auf dem Gerät; Namen von Personen sind verschlüsselte Realm-Daten}
  {source: docs/proposals/photos-ai-windows.md | Photos-KI unter Windows: Gesichter und Haustiere findet Control auf dem PC, mit YuNet und AuraFace}
:::

## Häufige Probleme {#problems}

### Photos bittet dich, Tenshu Control einzurichten

Photos bewahrt deine Mediathek in Tenshu Control auf, deshalb muss Control zuerst auf demselben
Gerät installiert und eingerichtet sein. Installiere Tenshu Control, öffne es und wähle **Auf
diesem Gerät neu beginnen** oder, wenn du Tenshu schon nutzt, **Ich habe Tenshu auf einem anderen
Gerät** (auf dem iPhone: **Start fresh on this device** bzw. **I have Tenshu on another
device**). Öffne dann Photos erneut.

::: ios
Sobald Control eingerichtet ist, muss es nicht geöffnet bleiben. Photos funktioniert eigenständig.
:::

### Photos zeigt „Tenshu Control ist nicht erreichbar“

::: ios
Photos zeigt, was bereits vorhanden ist, kann aber nichts Neues laden. Tippe auf **Einrichten**,
folge den Schritten in Tenshu Control und kehre dann zu Photos zurück.
:::

::: android
Deine Fotos erscheinen, sobald Control wieder läuft. Tippe auf **Control öffnen** und prüfe, dass
Tenshu Control installiert und eingerichtet ist. Kehre dann zu Photos zurück.
:::

::: windows
Deine Fotos erscheinen, sobald Control wieder läuft. Öffne Tenshu Control über das Startmenü und
prüfe, dass es eingerichtet ist. Kehre dann zu Photos zurück.
:::

### Meine Mediathek ist leer

Photos zeigt nur, was Tenshu Drive gesichert hat, auf diesem Gerät oder einem anderen in deinem
Realm. Prüfe der Reihe nach:

1. Tenshu Drive sichert auf mindestens einem deiner Geräte Fotos.
2. Kommen die Fotos von einem anderen Gerät, hat das sichernde Gerät einen Speicherplan (siehe
   unten).
3. Beide Geräte sind online. Öffne Photos auf beiden und gib ihm ein paar Minuten Zeit.

::: ios
### Ein Foto zeigt „Dieses Foto wurde noch nicht auf dieses Gerät heruntergeladen“

Das Foto ist in deiner Mediathek, aber sein Bild hat dieses iPhone noch nicht erreicht. Es kommt
an, sobald das Gerät, das es gesichert hat, es hochgeladen hat und beide Geräte online sind. Jenes
Gerät braucht einen Speicherplan (siehe unten).

### Photos zeigt „Not syncing. This device has no storage plan“

(„Keine Synchronisierung. Dieses Gerät hat keinen Speicherplan“.) Der Hinweis oben in Photos
sagt, dass deine Daten auf diesem Gerät bleiben, hier also deine Fotos. Sie sind sicher, können deine anderen
Geräte aber noch nicht erreichen. Tippe auf **Speicher einrichten**, um Tenshu Control zu öffnen,
und wähle dort einen Speicherplan (siehe unten).

### Photos zeigt „Storage full“

(„Speicher voll“.) Der Hinweis zeigt, wie viel deines Plans belegt ist. Deine Fotos bleiben auf
diesem Gerät und nichts wird gelöscht, aber neue Fotos können erst wieder synchronisiert werden,
wenn du Platz schaffst oder mehr Speicher holst. Tippe auf **Speicher verwalten**, um Tenshu
Control zu öffnen, und wähle unter **Speicher** einen größeren Plan.

### Meine Fotos bleiben auf diesem iPhone

Öffne Tenshu Control und gehe zu **Einstellungen**. Steht dort **Local only** (Nur lokal), hat
dieses Realm noch keinen Speicherplan, und deine Daten bleiben auf diesem iPhone. Öffne
**Speicher** und wähle einen Plan. Der kostenlose Plan braucht eine bestätigte E-Mail-Adresse.
Ein Einlösecode funktioniert auch ohne.

### People bleibt auf meinem iPhone leer

Photos auf dem iPhone und iPad gruppiert Gesichter noch nicht selbst. **People** (Personen) zeigt
die Personen, die ein Android-Telefon in deinem Realm gruppiert hat, sobald sie synchronisiert
sind. **Places** (Orte) zeigt die Orte, die Tenshu Timeline synchronisiert hat.
:::

::: android
### Photos zeigt „Not syncing. This device has no storage plan“

(„Keine Synchronisierung. Dieses Gerät hat keinen Speicherplan“.) Deine Fotos sind auf diesem
Gerät sicher, können deine anderen Geräte aber noch nicht erreichen. Tippe auf **Speicher einrichten** oder öffne Tenshu Control und wähle unter **Dienste** einen
Speicherplan. Der kostenlose Plan braucht eine bestätigte E-Mail-Adresse. Ein Einlösecode
funktioniert auch ohne.

### Photos zeigt „Storage full“

(„Speicher voll“.) Deine Fotos bleiben auf diesem Gerät und nichts wird gelöscht, aber neue Fotos
können nicht synchronisiert werden. Schaffe Platz oder tippe auf **Speicher verwalten** und wähle in Tenshu Control unter **Dienste** einen größeren Plan.

### Photos sagt, es sei neuer oder älter als Tenshu Control

Photos und Control müssen auf demselben Gerät zueinander passende Versionen haben, damit sie
weiter synchronisieren. Aktualisiere beide über Google Play. Alles, was bereits auf dem Gerät
ist, bleibt erhalten.

### People ist leer

Die Zeile unter **People** (Personen) sagt, warum:

- **To see people here, turn on "Group photos by people"** (Schalte „Fotos nach Personen
  gruppieren“ ein): Öffne Tenshu Control, **Einstellungen** → **Models**, und schalte es für
  **This device** ein.
- **To see people here, download the face models** (Lade die Gesichtsmodelle herunter): Lade sie
  in Tenshu Control unter **Einstellungen** → **Models** herunter.
- **People appear after this device indexes your photos** (Personen erscheinen, nachdem dieses
  Gerät deine Fotos durchgesehen hat): Das Telefon sieht deine Fotos durch, wenn es nicht benutzt
  wird und lädt. Lass es eine Weile am Ladegerät.
:::

::: windows
### Photos zeigt „Not syncing. This device has no storage plan“

(„Keine Synchronisierung. Dieses Gerät hat keinen Speicherplan“.) Deine Fotos sind auf diesem PC
sicher, können deine anderen Geräte aber noch nicht erreichen. Öffne Tenshu Control und wähle
unter **Dienste** einen Speicherplan. Der kostenlose Plan braucht eine bestätigte
E-Mail-Adresse. Ein Einlösecode funktioniert auch ohne.

### Die Suche findet keine Fotos nach dem, was auf ihnen ist

Die Zeile unter der Suche sagt, warum:

- **Searching photos by what's in them is switched off for this device** (Die Suche nach
  Bildinhalten ist auf diesem Gerät ausgeschaltet): Öffne Tenshu Control, **Einstellungen** →
  **Models**, und schalte **Search photos by description** ein.
- **Searching photos by what's in them needs a model on this device, and there isn't one yet**
  (Dafür braucht dieses Gerät ein Modell, und es gibt noch keins): Lade das Modell in Tenshu
  Control unter **Einstellungen** → **Models** herunter.
- **Your photos haven't been looked through on this device yet** (Deine Fotos wurden auf diesem
  Gerät noch nicht durchgesehen): Lass Tenshu Control eine Weile laufen und suche dann erneut.

RAW-Fotos, die du auf diesem PC hinzufügst, findet diese Suche, sobald die
**Rohbilderweiterung** von Microsoft installiert ist (siehe **Erste Schritte**).

### People ist leer

Die Zeile unter **People** (Personen) sagt, warum:

- **To see people here, turn on "Group photos by people" for this device in Control, under
  Settings → Models.** (Schalte „Fotos nach Personen gruppieren“ für dieses Gerät ein.) Öffne
  Tenshu Control, **Einstellungen** → **Models**, und schalte es für diesen PC ein.
- **To see people here, download the face models in Control, under Settings → Models.** (Lade
  die Gesichtsmodelle herunter.) Lade sie dort herunter.
- **People appear after this device looks through your photos. To start now, choose Index now
  in Control, under Settings → Models.** (Personen erscheinen, nachdem dieses Gerät deine Fotos
  durchgesehen hat. Um sofort zu beginnen, wähle in Control unter Einstellungen → Models
  „Jetzt indexieren“.) Klicke in Tenshu Control unter **Einstellungen** → **Models** auf
  **Index now** (Jetzt indexieren), um sofort zu beginnen, und lass Control laufen, während es
  deine Fotos durchsieht.
- **Control doesn't offer a face model for this device yet. Update Control, or try again later.**
  (Control bietet für dieses Gerät noch kein Gesichtsmodell an.) Aktualisiere Tenshu Control
  über den Microsoft Store oder versuche es später noch einmal.

### Nach einem Neustart wird nichts mehr synchronisiert

Das Synchronisieren übernimmt Tenshu Control, und nur, solange es läuft. Öffne es einmal, dann holt
es alles nach. Damit das von selbst passiert, schalte in den **Einstellungen** von Control **Bei
Anmeldung starten** ein. Schickt dich der Schalter zu Windows, aktiviere Tenshu Control dort unter
**Einstellungen** → **Apps** → **Autostart**.
:::

### Ich kann ein Foto nicht teilen oder exportieren

Photos kann Fotos noch nicht teilen oder exportieren. Um ein Foto zu bearbeiten, öffne es und
wähle **Edit** (Bearbeiten).

## Voraussetzungen {#requirements}

::: ios
- iOS 16 oder neuer, auf dem iPhone oder iPad.
- Tenshu Control, installiert und eingerichtet auf demselben Gerät.
- Um Fotos von diesem Gerät zu sichern: ein Speicherplan. Tenshu Drive ist optional.
:::

::: android
- Android 7.0 oder neuer.
- Tenshu Control, installiert und eingerichtet auf demselben Gerät.
- Tenshu Drive, um Fotos von diesem Gerät zu sichern.
:::

::: windows
- Windows 10 ab Version 1809 oder Windows 11, auf einem 64-Bit-PC (x64).
- Tenshu Control, installiert und eingerichtet auf demselben PC.
- Tenshu Drive, um Fotos von diesem PC hinzuzufügen.
:::

- Zum Synchronisieren zwischen Geräten: ein Speicherplan. Der kostenlose Plan bietet 5 GB.

## Kontakt {#contact}

Schreib an [support@tenshu.app](mailto:support@tenshu.app). Sag uns, welche App und welches Gerät
du nutzt und was du auf dem Bildschirm siehst.

**Der Support wird dich nie nach deiner Wiederherstellungsphrase fragen.** Niemand bei Tenshu
braucht sie, niemals. Wer sie hat, kann alles in deinem Konto öffnen.
