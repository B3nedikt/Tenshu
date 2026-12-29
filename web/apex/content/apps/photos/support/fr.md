---
# Tenshu Photos support, French — a translation of en.md (store-presence-and-support-pages.md §4).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# ⚖️ The privacy section follows the English one, which is under counsel review: any change counsel
# makes there must be carried over here.
# App labels: the apps have no French translation, so a French device shows them in English. Every
# label stays in English, in bold, with a French gloss in parentheses on first use.
app: photos
name: Tenshu Photos
lang: fr
reviewed: false
title: Assistance Tenshu Photos
description: Aide pour Tenshu Photos sur {platform} : comment démarrer, comment vos photos restent privées, réponses aux problèmes courants et comment joindre l’assistance.
platforms: ios, android, windows
defaultPlatform: ios
---

## Premiers pas {#get-started}

Tenshu Photos affiche vos photos et vidéos dans une seule photothèque, identique sur chacun de vos
appareils. Tenshu Drive sauvegarde vos photos, et Photos affiche ce qui a été sauvegardé, depuis
cet appareil et vos autres appareils. Photos fonctionne
avec Tenshu Control, qui conserve vos clés et relie vos appareils. Configurez d’abord Control.

::: ios
Sur iPhone et iPad, Tenshu Drive sauvegarde vos photos lorsqu’il est installé. Sans Drive, Photos peut les sauvegarder lui-même : **Réglages** → **Sauvegarde**.

1. **Installez Tenshu Control** depuis l’App Store, puis ouvrez-le.
   ![Écran d’accueil de Tenshu Control sur iPhone, avec les boutons « Start fresh on this device », « I have Tenshu on another device » et « Recover from a recovery phrase »](shot:control/01-welcome)
2. **Configurez Control.** Touchez **Start fresh on this device** (Repartir de zéro sur cet
   appareil), puis **Continue** (Continuer). Notez votre phrase de récupération et gardez-la en
   lieu sûr. Touchez ensuite **Turn on sync** (Activer la synchronisation) et saisissez votre
   adresse e-mail pour obtenir une offre de stockage. Sans offre, vos données restent sur cet
   iPhone. Si vous utilisez déjà Tenshu sur un autre appareil, touchez plutôt **I have Tenshu on
   another device** (J’ai Tenshu sur un autre appareil), pour que vos photos puissent atteindre
   cet iPhone.
   ![Tenshu Control affichant « You're set up » (Tout est prêt), avec un lien « Turn on sync » au-dessus des 24 mots de la phrase de récupération](shot:control/03-recovery-phrase)
3. **Sauvegardez vos photos avec Tenshu Drive.** Pour mettre les photos de cet iPhone dans votre
   photothèque, installez Tenshu Drive depuis l’App Store et sauvegardez-y vos photos. Drive demande
   l’accès à votre photothèque. Sans Drive, activez plutôt **Back up my photos** (Sauvegarder mes
   photos) dans les **Réglages** de Photos : Photos ne demande l’accès qu’à ce moment-là. Si vos photos sont déjà sauvegardées
   depuis un autre appareil, vous pouvez passer cette étape.
4. **Installez Tenshu Photos** depuis l’App Store, puis ouvrez-le. Photos trouve Control tout
   seul. S’il vous demande de configurer Tenshu Control, terminez d’abord l’étape 2. Photos s’ouvre
   sur **Library** (Photothèque), qui affiche **No Photos Yet** (Pas encore de photos) jusqu’à
   l’arrivée de vos photos sauvegardées.
   ![La photothèque de Tenshu Photos sur iPhone : une mosaïque de photos, groupées par jour](shot:01-library)
5. **Parcourez votre photothèque.** Le bouton en haut de **Library** change le regroupement : une
   mosaïque, ou par jour, mois ou année. Faites glisser la barre de défilement sur le côté pour
   sauter d’une année à l’autre.
   ![La photothèque de Tenshu Photos, groupée par mois](shot:05-months)
6. **Ouvrez une photo.** Touchez-la pour la voir en plein écran. Écartez deux doigts pour zoomer,
   et balayez pour passer à la suivante. Touchez le cœur pour l’ajouter à vos **Favourites**
   (Favoris). Sous **More** (Plus), **About** (Infos) affiche sa date, ses détails et ses albums,
   et vous pouvez choisir **Add to Album** (Ajouter à l’album) ou **Move to Trash** (Mettre à la
   corbeille).
   ![Une photo en plein écran dans Tenshu Photos, marquée comme favori avec son cœur](shot:04-viewer)
7. **Créez des albums.** Ouvrez **Collections** et touchez **New album** (Nouvel album). Pour
   ajouter des photos, maintenez le doigt sur l’une d’elles dans **Library**, touchez les autres
   que vous voulez, puis touchez **Add to Album**. Dans un album, le bouton **Album options**
   (Options de l’album) le renomme ou le supprime. Supprimer un album conserve ses photos.
   ![Un album dans Tenshu Photos, avec ses photos en grille](shot:03-album)
8. **Trouvez les doublons et videz la corbeille.** **Collections** contient aussi vos
   **Favourites**, vos années, **Duplicates** (Doublons) et la **Trash** (Corbeille).
   **Duplicates** trouve les copies exactes d’une même photo. Chaque série indique **N identical
   copies — tap the one to keep** (N copies identiques — touchez celle à garder) : touchez cette
   copie, puis confirmez **Move the other copies to the trash?** (Mettre les autres copies à la
   corbeille ?) avec **Move to Trash**. Si l’interrupteur **Delete permanently** (Supprimer
   définitivement) est activé, les autres copies sont plutôt supprimées définitivement
   (**Delete for Good**). Dans la **Trash**, restaurez une photo,
   supprimez-la définitivement ou videz toute la corbeille.
   ![Les collections de Tenshu Photos : favoris, doublons, albums avec leurs couvertures, les années et la corbeille](shot:02-collections)
9. **Recherchez.** Touchez **Search** (Rechercher) et tapez une partie d’un nom de fichier, par
   exemple `IMG_74`.
10. **Regroupez les photos par personne (facultatif).** À partir d’iOS 26, Photos peut afficher
    les personnes présentes sur vos photos sous **Collections** → **People & pets** (Personnes et
    animaux). C’est désactivé tant que vous ne l’activez pas : dans Photos, ouvrez **Settings** →
    **Models** (Modèles), téléchargez le modèle de visages, ouvrez **Group photos by people**
    (Regrouper les photos par personne) et activez-le pour cet iPhone. Les personnes apparaissent
    une fois que Photos a parcouru vos photos, ce qu’il fait lorsque l’iPhone est inactif et en
    charge, ou tout de suite si vous touchez **Index now** (Indexer maintenant). Pour corriger un
    nom, ouvrez la personne et touchez **Rename** (Renommer).
:::

::: android
1. **Installez Tenshu Control** depuis Google Play, puis ouvrez-le.
   ![Écran d’accueil de Tenshu Control sur Android, avec les boutons « Start fresh on this device », « I have Tenshu on another device » et « Recover from a recovery phrase »](shot:control/01-welcome)
2. **Configurez Control.** Touchez **Start fresh on this device** (Repartir de zéro sur cet
   appareil), puis **Continue** (Continuer). Sur **You're set up** (Tout est prêt), touchez **Turn
   on sync** (Activer la synchronisation) et saisissez votre adresse e-mail pour obtenir l’offre de
   stockage gratuite, pour que vos photos puissent atteindre vos autres appareils. Touchez ensuite
   **Continue**. Sans offre, vos données restent sur ce téléphone, et vous pourrez en choisir une plus
   tard dans **Services**. Notez votre phrase de récupération sous **Settings** (Paramètres) →
   **Set up account recovery** (Configurer la récupération du compte), et gardez-la en lieu sûr.
   ![Écran « Pick a plan » (Choisir une offre) de Tenshu Control avec l’offre Free](shot:control/10-services)
3. **Sauvegardez vos photos avec Tenshu Drive.** Pour mettre les photos de ce téléphone dans votre
   photothèque, installez Tenshu Drive depuis Google Play et configurez-y la sauvegarde. Si vos
   photos sont déjà sauvegardées depuis un autre appareil, vous pouvez passer cette étape.
4. **Installez Tenshu Photos** depuis Google Play, puis ouvrez-le. Photos se connecte à Control
   tout seul. S’il affiche **Set up Tenshu Control** (Configurer Tenshu Control), terminez d’abord
   l’étape 2. Photos s’ouvre sur **Photos**, votre photothèque.
5. **Parcourez votre photothèque.** Le bouton en haut change le regroupement : une mosaïque, ou par
   jour, mois ou année. Faites glisser la barre de défilement sur le côté pour sauter d’une année à
   l’autre. Touchez une photo pour la voir en plein écran, écartez deux doigts pour zoomer, et
   balayez pour passer à la suivante. Touchez l’étoile pour en faire un favori.
6. **Créez des albums.** Ouvrez **Collections** et touchez **New album** (Nouvel album). Pour
   ajouter des photos, maintenez le doigt sur l’une d’elles dans votre photothèque, touchez les
   autres que vous voulez, puis touchez l’icône **+** (**Add to album**, Ajouter à l’album).
   L’icône de corbeille les met à la corbeille. Dans une photo, **More** (Plus) propose les deux
   mêmes actions.
7. **Trouvez les doublons et videz la corbeille.** **Collections** contient aussi vos favoris, vos
   années, **Duplicates** (Doublons) et la **Trash** (Corbeille).
   **Duplicates** trouve les copies exactes d’une même photo. Chaque série indique **N identical
   copies — tap the one to keep** (N copies identiques — touchez celle à garder) : touchez cette
   copie, puis confirmez **Move the other copies to the trash?** (Mettre les autres copies à la
   corbeille ?) avec **Move to Trash**. Si l’interrupteur **Delete permanently** (Supprimer
   définitivement) est activé, les autres copies sont plutôt supprimées définitivement
   (**Delete for Good**). Dans la **Trash**, que **Settings** (Paramètres) ouvre aussi, restaurez une
   photo, supprimez-la définitivement ou videz toute la corbeille.
8. **Recherchez.** Touchez la loupe en haut de votre photothèque et tapez une partie d’un nom de
   fichier.
9. **Sauvegardez depuis Photos, et voyez ce qui est sauvegardé.** Dès que ce téléphone sauvegarde
   au moins un dossier, **Settings** les liste sous **Backed up from this device** (Sauvegardé
   depuis cet appareil), avec ce que chacun est en train de faire. Désactiver un dossier arrête sa
   sauvegarde. En dessous :
   - **Back up a folder** (Sauvegarder un dossier) liste les dossiers de photos de ce téléphone.
     Un dossier que vous activez est sauvegardé par Photos ou par Drive, selon l’appli qui
     fonctionne : les deux partagent une seule sauvegarde. Photos ne demande pas lui-même l’accès à
     vos photos : si la liste est vide, autorisez-le dans les **Paramètres** du téléphone →
     **Applications** → **Photos** → **Autorisations** → **Photos et vidéos**.
   - **Skip photos already in Tenshu** (Ignorer les photos déjà dans Tenshu) n’envoie pas une photo
     dont une copie exacte est déjà enregistrée, même depuis un autre appareil.
   - **Play videos in the grid** (Lire les vidéos dans la grille) lit les vidéos sans le son dans
     votre photothèque, une à la fois.

   Tant que rien n’est sauvegardé depuis ce téléphone, **Settings** n’affiche aucun dossier et
   indique de configurer la sauvegarde dans Tenshu Drive.
10. **Regroupez les photos par personne (facultatif).** Sur Android, Photos peut afficher les
    personnes présentes sur vos photos sous **Collections** → **People** (Personnes). C’est
    désactivé tant que vous ne l’activez pas : dans Tenshu Control, ouvrez **Settings** →
    **Models** (Modèles), téléchargez les modèles de visages et activez **Group photos by people**
    (Regrouper les photos par personne) pour **This device** (Cet appareil). Les personnes
    apparaissent une fois que le téléphone a parcouru vos photos, ce qu’il fait lorsqu’il est
    inactif et en charge.
:::

::: windows
Sous Windows, Photos affiche les photos de votre photothèque Tenshu. Tenshu Drive ajoute les
photos de ce PC.

1. **Installez Tenshu Control** depuis le Microsoft Store, puis ouvrez-le. Control se trouve dans
   la zone de notification, à côté de l’horloge.
   ![Fenêtre d’accueil de Tenshu Control sous Windows, avec les boutons « Start fresh on this device », « I have Tenshu on another device » et « Recover from a recovery phrase »](shot:control/01-welcome)
2. **Configurez Control.** Cliquez sur **Start fresh on this device** (Repartir de zéro sur cet
   appareil). Ouvrez ensuite **Services** et choisissez une offre de stockage, pour que vos photos
   puissent atteindre vos autres appareils. Sans offre, vos photos restent sur ce PC. Notez votre
   phrase de récupération quand Control l’affiche, et gardez-la en lieu sûr. Si vous utilisez déjà
   Tenshu sur un autre appareil, choisissez plutôt **I have Tenshu on another device** (J’ai
   Tenshu sur un autre appareil), pour que vos photos puissent atteindre ce PC.
   ![Écran « Services » de Tenshu Control avec les offres Free, Basic et Premium](shot:control/10-services)
3. **Ajoutez des photos avec Tenshu Drive.** Pour mettre les photos de ce PC dans votre
   photothèque, installez Tenshu Drive depuis le Microsoft Store et envoyez-les depuis Drive. Si
   vos photos sont déjà sauvegardées depuis un autre appareil, vous pouvez passer cette étape.
4. **Installez Tenshu Photos** depuis le Microsoft Store, puis ouvrez-le. Photos se connecte à
   Control tout seul. S’il affiche **Set up Tenshu Control** (Configurer Tenshu Control), terminez
   d’abord l’étape 2. Photos s’ouvre sur **Photos**, votre photothèque.
   ![La photothèque de Tenshu Photos sous Windows : une mosaïque de photos, regroupées par jour](shot:01-library)
5. **Parcourez votre photothèque.** Le bouton en haut change le regroupement : une mosaïque, ou par
   jour, mois ou année. Faites glisser la barre de défilement sur le côté pour sauter d’une année à
   l’autre. Cliquez sur une photo pour la voir en grand, zoomez, et passez à la suivante. Sous
   **More** (Plus), **About** (À propos) affiche sa date, ses détails et ses albums.
6. **Créez des albums et des favoris.** Dans une photo, cliquez sur l’étoile pour en faire un
   favori. Ouvrez **Collections** et cliquez sur **New album** (Nouvel album). Dans une photo,
   **Add to** (Ajouter à) la met dans un album, et **Bin** (Corbeille) la met à la corbeille.
7. **Voyez vos photos par lieu.** Si vous utilisez Tenshu Timeline, **Places** (Lieux) dans
   **Collections** affiche vos photos selon les lieux où vous êtes allé.
8. **Modifiez une photo.** Dans une photo, cliquez sur **Edit** (Modifier). **Crop** (Recadrer)
   recadre, fait pivoter et redresse, **Adjust** (Ajuster) change la lumière et les couleurs,
   **Filters** (Filtres) lui donne un style, et **Markup** (Annotation) dessine dessus, ajoute du
   texte ou masque en noir ce que vous voulez cacher. **Save** (Enregistrer) garde votre original :
   **Revert to original** (Revenir à l’original), dans la photo, le rétablit. **Save as copy**
   (Enregistrer une copie), sous **More options** (Plus d’options), crée plutôt une nouvelle photo.
9. **Trouvez les doublons et videz la corbeille.** **Collections** contient aussi vos favoris, vos
   années, **Duplicates** (Doublons) et la **Trash** (Corbeille). **Duplicates** trouve les copies
   exactes d’une même photo. Chaque série indique **N identical copies. Choose the one to keep.**
   (N copies identiques. Choisissez celle à garder.) : cliquez sur cette copie, puis confirmez
   **Move the other copies to the trash?** (Mettre les autres copies à la corbeille ?) avec **Move
   to Trash**. Dans la **Trash**, restaurez une photo, supprimez-la définitivement ou videz toute
   la corbeille.
10. **Recherchez.** Cliquez sur **Search** (Rechercher) en haut de votre photothèque et tapez une
    partie d’un nom de fichier. Pour chercher selon le contenu de vos photos, par exemple `plage`
    ou `chien`, ouvrez Tenshu Control, allez dans **Settings** → **Models** (Modèles), téléchargez
    le modèle et activez **Search photos by description** (Rechercher des photos par
    description). La recherche se fait alors sur ce PC.
11. **Regroupez les photos par personne et par animal (facultatif).** Photos peut afficher les
    personnes présentes sur vos photos sous **Collections** → **People** (Personnes). C’est
    désactivé tant que vous ne l’activez pas : dans Tenshu Control, ouvrez **Settings** →
    **Models** (Modèles), téléchargez les modèles de visages et activez **Group photos by
    people** (Regrouper les photos par personne) pour ce PC. Pour regrouper aussi vos animaux,
    téléchargez les modèles d’animaux et activez **Recognise your pets** (Reconnaître vos
    animaux) dans le même écran ;
    **Collections** affiche alors **People & pets** (Personnes et animaux). Les personnes
    apparaissent une fois que ce PC a parcouru vos photos : cliquez sur **Index now** (Indexer
    maintenant) dans le même écran pour commencer tout de suite, et laissez Control tourner.

**Les photos HEIC**, comme celles d’un iPhone, s’ouvrent sous Windows avec deux extensions du
Microsoft Store : l’**HEIF Image Extension** (Extension d’image HEIF), gratuite, et les **HEVC
Video Extensions** (Extensions vidéo HEVC), payantes sur certains PC. Beaucoup de PC ont déjà
les deux. Avec les deux, les photos HEIC ont une miniature, s’ouvrent dans la visionneuse et sont
parcourues pour la recherche et **People**. S’il en manque une, Photos affiche **This format
can't be opened on this PC** (Ce format ne peut pas être ouvert sur ce PC), nomme l’extension à
installer et propose **Open Microsoft Store** (Ouvrir le Microsoft Store).

**Les photos RAW** d’un appareil photo s’ouvrent sous Windows avec la **Raw Image Extension**
(Extension d’image RAW) gratuite de Microsoft, dans le Microsoft Store. Avec elle, les photos RAW
ajoutées sur ce PC ont une miniature, s’ouvrent dans la visionneuse et sont parcourues pour la
recherche et **People**. Si elle manque, Photos affiche **This format can't be opened on this
PC** (Ce format ne peut pas être ouvert sur ce PC), nomme l’extension et propose **Open
Microsoft Store** (Ouvrir le Microsoft Store).

**Pas encore sous Windows :** les vidéos n’affichent pas d’image d’aperçu et ne se lisent pas
dans la grille.
:::

## Comment Tenshu Photos protège vos photos {#privacy}

- **Vos photos sont chiffrées sur votre appareil avant d’être envoyées.** Les serveurs de Tenshu
  ne stockent que des données chiffrées, et ils n’ont pas les clés pour les lire. Seuls vos propres
  appareils peuvent lire vos photos. Vos albums et vos favoris sont chiffrés eux aussi. Le serveur
  voit tout de même certains faits dont il a besoin pour synchroniser : la quantité de données que
  vous stockez, le nombre de vos appareils et le moment où ils se synchronisent.
  {source: docs/sync/threat-model.md | Modèle de menace, invariant I1, actifs A5 (données utilisateur) et A6 (métadonnées), T-T-07}
  {source: AGENTS.md | House Rule 1 : le relais ne voit que du texte chiffré}
- **Photos n’a ni publicité ni outil d’analyse.**
  {source: store/photos/privacy-label.md | Étiquette de confidentialité de Photos : aucun suivi, aucun SDK de publicité ou d’analyse}
  {source: ios/photos-ios/Resources/PrivacyInfo.xcprivacy | Manifeste de confidentialité iOS de Photos : aucun suivi, rien de collecté}
- **Sans offre de stockage, vos photos restent sur cet appareil.** Vos photos ne partent vers les
  serveurs de Tenshu, chiffrées, qu’une fois la synchronisation activée.
  {source: docs/adr/0019-storage-capacity-gating.md | ADR 0019, capacité de stockage : sans abonnement, aucun trafic vers le relais}

::: ios
- **Photos ne lit la photothèque de votre appareil qu’après l’activation de la sauvegarde.** Jusque-là,
  il ne voit que les photos que vous choisissez. Si Tenshu Drive est installé, c’est Drive qui
  sauvegarde, et Photos ne lit pas la photothèque.
  {source: ios/photos-ios/Sources/PhotoBackup.swift | L’interrupteur de la sauvegarde est le seul endroit où Photos demande l’accès à la photothèque}
  {source: store/photos/privacy-label.md | « Photos ne lit la photothèque qu’après l’activation de Réglages → Sauvegarde par l’utilisateur »}
- **Le regroupement par personne se fait sur votre iPhone, et seulement une fois activé.** Photos
  trouve et compare les visages sur l’appareil, avec Vision d’Apple et un modèle de visages qu’il
  télécharge depuis Tenshu. Ce qu’il apprend d’un visage ne quitte jamais votre iPhone. Les noms
  que vous donnez aux personnes sont conservés dans votre photothèque chiffrée, comme vos albums.
  {source: docs/sync/threat-model.md | Modèle de menace A40 : les empreintes de visage restent sur l’appareil ; les noms des personnes sont des données chiffrées du realm}
  {source: docs/proposals/ios-face-grouping.md | Visages sur iOS : Apple Vision et AuraFace sur Core ML, consentement à deux interrupteurs}
:::

::: android
- **Sur Android, Photos ne peut pas utiliser Internet lui-même.** Vos photos atteignent vos autres
  appareils via Tenshu Control, chiffrées. Si vous l’autorisez à voir vos photos et vidéos, Photos
  s’en sert uniquement pour lister les dossiers de ce téléphone dans **Back up a folder**, et ne
  sauvegarde que les dossiers que vous activez.
  {source: apps/photos/photos-android/src/main/AndroidManifest.xml | Manifeste Android : l’autorisation INTERNET est retirée ; READ_MEDIA_IMAGES et READ_MEDIA_VIDEO pour lister les dossiers du téléphone}
  {source: apps/photos/photos-shared-ui/src/commonMain/kotlin/app/tenshu/photos/ui/screens/settings/SettingsScreen.kt | Paramètres : sauvegarder un dossier, une sauvegarde partagée avec Drive}
- **Le regroupement par personne se fait sur votre téléphone, et seulement une fois que vous
  l’avez activé.** Tenshu Control trouve les visages sur le téléphone. La bibliothèque qu’il
  utilise pour cela, MediaPipe, n’envoie rien à Google ni à qui que ce soit. Les groupes sont
  conservés dans votre photothèque chiffrée, comme vos albums.
  {source: docs/proposals/inference-service.md | Service d’inférence : modèles sur l’appareil, consentement à deux interrupteurs, l’absence de réponse vaut non}
  {source: apps/control/control/src/main/AndroidManifest.xml | Manifeste Android de Control : le backend d’envoi de datatransport de Google est retiré}
:::

::: windows
- **La recherche par contenu se fait sur votre PC, et seulement une fois que vous l’avez
  activée.** Le modèle est téléchargé une fois, et Tenshu Control l’exécute sur ce PC. Vos photos
  ne sont jamais envoyées à un serveur pour être analysées.
  {source: docs/proposals/inference-service.md | Service d’inférence : modèles sur l’appareil, consentement à deux interrupteurs, l’absence de réponse vaut non}
  {source: store/photos/windows/en-US/description.txt | Fiche Microsoft Store de Photos : les fonctions d’IA tournent sur l’appareil}
- **Le regroupement par personne et par animal se fait sur votre PC, et seulement une fois que
  vous l’avez activé.** Tenshu Control trouve les visages ainsi que vos chats et vos chiens sur ce
  PC. Ce qu’il apprend d’un visage ou d’un animal ne quitte jamais votre PC. Seuls les noms que
  vous leur donnez sont synchronisés, conservés dans votre photothèque chiffrée comme vos albums.
  {source: docs/sync/threat-model.md | Modèle de menace A40 : les empreintes de visage restent sur l’appareil ; les noms des personnes sont des données chiffrées du realm}
  {source: docs/proposals/photos-ai-windows.md | IA de Photos sous Windows : Control trouve les visages et les animaux sur le PC, avec YuNet et AuraFace}
:::

## Problèmes courants {#problems}

### Photos vous demande de configurer Tenshu Control

Photos conserve votre photothèque dans Tenshu Control : Control doit donc d’abord être installé et
configuré sur le même appareil. Installez Tenshu Control, ouvrez-le et choisissez **Start fresh on
this device** (Repartir de zéro sur cet appareil), ou **I have Tenshu on another device** (J’ai
Tenshu sur un autre appareil) si vous utilisez déjà Tenshu. Ouvrez ensuite Photos à nouveau.

::: ios
Une fois Control configuré, il n’a pas besoin de rester ouvert. Photos fonctionne de façon
autonome.
:::

### Photos affiche « Can't reach Tenshu Control »

::: ios
(« Impossible de joindre Tenshu Control ».) Photos affiche ce qu’il a déjà, mais ne peut rien
charger de nouveau. Touchez **Set up** (Configurer) et suivez les étapes dans Tenshu Control, puis
revenez dans Photos.
:::

::: android
(« Impossible de joindre Tenshu Control ».) Vos photos apparaîtront dès que Control fonctionnera
à nouveau. Touchez **Open Control** (Ouvrir Control) et vérifiez que Tenshu Control est installé
et configuré, puis revenez dans Photos.
:::

::: windows
(« Impossible de joindre Tenshu Control ».) Vos photos apparaîtront dès que Control fonctionnera
à nouveau. Ouvrez Tenshu Control depuis le menu Démarrer et vérifiez qu’il est configuré, puis
revenez dans Photos.
:::

### Ma photothèque est vide

Photos n’affiche que ce que Tenshu Drive a sauvegardé, sur cet appareil ou sur un autre de votre
realm. Vérifiez, dans l’ordre :

1. Tenshu Drive sauvegarde des photos sur au moins un de vos appareils.
2. Si les photos viennent d’un autre appareil, celui qui les sauvegarde a une offre de stockage
   (voir ci-dessous).
3. Les deux appareils sont en ligne. Ouvrez Photos sur les deux et laissez-lui quelques minutes.

::: ios
### Une photo affiche « This photo hasn't been downloaded to this device yet »

(« Cette photo n’a pas encore été téléchargée sur cet appareil ».) La photo est dans votre
photothèque, mais son image n’a pas encore atteint cet iPhone. Elle arrive dès que l’appareil qui
l’a sauvegardée l’a envoyée et que les deux appareils sont en ligne. Cet autre appareil a besoin
d’une offre de stockage (voir ci-dessous).

### Photos affiche « Not syncing. This device has no storage plan »

(« Pas de synchronisation. Cet appareil n’a pas d’offre de stockage ».) Le bandeau en haut de
Photos indique que vos données restent sur cet appareil, c’est-à-dire vos photos. Elles sont en sécurité,
mais ne peuvent pas encore atteindre vos autres appareils. Touchez **Set up storage** (Configurer le stockage) pour ouvrir Tenshu Control, puis choisissez une offre de stockage (voir ci-dessous).

### Photos affiche « Storage full »

(« Stockage plein ».) Le bandeau indique la part de votre offre déjà utilisée. Vos photos restent
sur cet appareil et rien n’est supprimé, mais les nouvelles photos ne peuvent pas être
synchronisées tant que vous n’avez pas libéré de l’espace ou obtenu plus de stockage. Touchez
**Manage storage** pour ouvrir Tenshu Control, et choisissez une offre plus grande sous
**Storage** (Stockage).

### Mes photos restent sur cet iPhone

Ouvrez Tenshu Control et allez dans **Settings** (Réglages). S’il indique **Local only** (Local
uniquement), ce realm n’a pas encore d’offre de stockage : vos données restent donc sur cet
iPhone. Ouvrez **Storage** (Stockage) et choisissez une offre. L’offre gratuite demande une
adresse e-mail vérifiée. Un code d’activation fonctionne sans.

### People reste vide sur mon iPhone

Sur iPhone et iPad, Photos ne regroupe pas encore les visages lui-même. **People** (Personnes)
affiche les personnes regroupées par un téléphone Android de votre realm, une fois synchronisées.
**Places** (Lieux) affiche les lieux que Tenshu Timeline a synchronisés.
:::

::: android
### Photos affiche « Not syncing. This device has no storage plan »

(« Pas de synchronisation. Cet appareil n’a pas d’offre de stockage ».) Vos photos sont en
sécurité sur cet appareil, mais ne peuvent pas encore atteindre vos autres appareils. Touchez
**Set up storage** (Configurer le stockage), ou ouvrez Tenshu Control et choisissez une offre de
stockage dans **Services**. L’offre gratuite demande une adresse e-mail vérifiée. Un code
d’activation fonctionne sans.

### Photos affiche « Storage full »

(« Stockage plein ».) Vos photos restent sur cet appareil et rien n’est supprimé, mais les
nouvelles photos ne peuvent pas être synchronisées. Libérez de l’espace, ou touchez **Manage
storage** (Gérer le stockage) et choisissez une offre plus grande dans Tenshu Control, sous
**Services**.

### Photos indique qu’il est plus récent ou plus ancien que Tenshu Control

Photos et Control doivent avoir des versions compatibles sur le même appareil pour continuer à se
synchroniser. Mettez les deux à jour depuis Google Play. Tout ce qui se trouve déjà sur l’appareil
reste en sécurité.

### People est vide

La ligne sous **People** (Personnes) indique pourquoi :

- **To see people here, turn on "Group photos by people"** (Activez « Regrouper les photos par
  personne ») : ouvrez Tenshu Control, **Settings** → **Models**, et activez-le pour **This
  device**.
- **To see people here, download the face models** (Téléchargez les modèles de visages) :
  téléchargez-les dans Tenshu Control, sous **Settings** → **Models**.
- **People appear after this device indexes your photos** (Les personnes apparaissent une fois que
  cet appareil a parcouru vos photos) : le téléphone parcourt vos photos lorsqu’il est inactif et
  en charge. Laissez-le un moment sur le chargeur.
:::

::: windows
### Photos affiche « Not syncing. This device has no storage plan »

(« Pas de synchronisation. Cet appareil n’a pas d’offre de stockage ».) Vos photos sont en
sécurité sur ce PC, mais ne peuvent pas encore atteindre vos autres appareils. Ouvrez Tenshu
Control et choisissez une offre de stockage dans **Services**. L’offre gratuite demande une
adresse e-mail vérifiée. Un code d’activation fonctionne sans.

### La recherche ne trouve pas les photos par leur contenu

La ligne sous la recherche indique pourquoi :

- **Searching photos by what's in them is switched off for this device** (La recherche par
  contenu est désactivée sur cet appareil) : ouvrez Tenshu Control, **Settings** → **Models**, et
  activez **Search photos by description** (Rechercher des photos par description).
- **Searching photos by what's in them needs a model on this device, and there isn't one yet**
  (Il faut un modèle sur cet appareil, et il n’y en a pas encore) : téléchargez le modèle dans
  Tenshu Control, sous **Settings** → **Models**.
- **Your photos haven't been looked through on this device yet** (Vos photos n’ont pas encore été
  parcourues sur cet appareil) : laissez Tenshu Control tourner un moment, puis cherchez à
  nouveau.

Les photos RAW ajoutées sur ce PC sont trouvées de cette façon une fois la **Raw Image
Extension** de Microsoft installée (voir **Premiers pas**).

### People est vide

La ligne sous **People** (Personnes) indique pourquoi :

- **To see people here, turn on "Group photos by people" for this device in Control, under
  Settings → Models.** (Activez « Regrouper les photos par personne » pour cet appareil.)
  Ouvrez Tenshu Control, **Settings** → **Models**, et activez-le pour ce PC.
- **To see people here, download the face models in Control, under Settings → Models.**
  (Téléchargez les modèles de visages.) Téléchargez-les à cet endroit.
- **People appear after this device looks through your photos. To start now, choose Index now
  in Control, under Settings → Models.** (Les personnes apparaissent une fois que cet appareil a
  parcouru vos photos. Pour commencer tout de suite, choisissez « Indexer maintenant » dans
  Control, sous Settings → Models.) Cliquez sur **Index now** (Indexer maintenant) dans Tenshu
  Control, sous **Settings** → **Models**, pour commencer tout de suite, et laissez Control
  tourner pendant qu’il parcourt vos photos.
- **Control doesn't offer a face model for this device yet. Update Control, or try again later.**
  (Control ne propose pas encore de modèle de visages pour cet appareil.) Mettez Tenshu Control à
  jour depuis le Microsoft Store, ou réessayez plus tard.

### Plus rien ne se synchronise après un redémarrage

C’est Tenshu Control qui synchronise, et seulement lorsqu’il est lancé. Ouvrez-le une fois, et il
rattrape tout. Pour que cela se fasse tout seul, activez **Start at login** (Démarrer à la
connexion) dans les **Settings** (Paramètres) de Control. Si l’interrupteur vous renvoie vers
Windows, activez-y Tenshu Control sous **Paramètres** → **Applications** → **Démarrage**.
:::

### Je ne peux pas partager ni exporter une photo

Photos ne peut pas encore partager ni exporter des photos. Pour modifier une photo, ouvrez-la et
choisissez **Edit** (Modifier).

## Configuration requise {#requirements}

::: ios
- iOS 16 ou version ultérieure, sur iPhone ou iPad.
- Tenshu Control, installé et configuré sur le même appareil.
- Pour sauvegarder les photos de cet appareil : un forfait de stockage. Tenshu Drive est facultatif.
:::

::: android
- Android 7.0 ou version ultérieure.
- Tenshu Control, installé et configuré sur le même appareil.
- Tenshu Drive, pour sauvegarder les photos de cet appareil.
:::

::: windows
- Windows 10 version 1809 ou ultérieure, ou Windows 11, sur un PC 64 bits (x64).
- Tenshu Control, installé et configuré sur le même PC.
- Tenshu Drive, pour ajouter des photos depuis ce PC.
:::

- Pour synchroniser entre appareils : une offre de stockage. L’offre gratuite comprend 5 Go.

## Contact {#contact}

Écrivez à [support@tenshu.app](mailto:support@tenshu.app). Indiquez-nous l’appli et l’appareil
que vous utilisez, et ce que vous voyez à l’écran.

**L’assistance ne vous demandera jamais votre phrase de récupération.** Personne chez Tenshu n’en
a besoin, jamais. Quiconque la possède peut tout ouvrir dans votre compte.
