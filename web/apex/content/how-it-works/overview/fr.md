---
# Fonctionnement de Tenshu, French: a translation of en.md (support-pages/howItWorks.ts).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# Same sections, sources and links as en.md (howItWorks.test.ts); terms as on the French support
# pages (realm, phrase de récupération, associer, code de confirmation). No em dash.
lang: fr
reviewed: false
title: Fonctionnement de Tenshu : chiffrement, clés et appareils
description: Comment Tenshu chiffre vos données, ce que nos serveurs peuvent voir ou non, quelle cryptographie Tenshu utilise et pourquoi, comment un appareil rejoint ou quitte votre realm, et contre quoi Tenshu ne protège pas.
heading: Fonctionnement de Tenshu
---

Cette page s’adresse à ceux qui veulent savoir ce qui se passe sous le capot. Chaque affirmation
renvoie au document de conception qui la fonde, pour que vous puissiez la vérifier, et les limites
figurent aussi sur cette page, et non en petits caractères.

## En bref {#short-version}

- **Vos appareils chiffrent toutes vos données avant qu’elles ne les quittent.** Les serveurs de Tenshu ne
  stockent et ne transmettent que des données chiffrées, et seuls vos appareils détiennent les
  clés pour les lire.
  {source: docs/sync/threat-model.md | Modèle de menace, invariant I1}
  {source: AGENTS.md | House Rule 1 : le relais ne voit que des données chiffrées}
- **Nous avons conçu Tenshu en partant du principe que notre propre serveur pourrait être piraté,
  soumis à des pressions ou malhonnête.** Le protocole ne lui fait pas confiance, et le chiffrement sur vos
  appareils doit tenir même si la connexion vers lui est interceptée.
  {source: docs/sync/threat-model.md | Modèle de menace §2, posture de sécurité}
- **Un nouvel appareil obtient vos clés auprès de l’un de vos appareils, ou à partir de votre phrase de récupération.** Vous l’approuvez sur un appareil que vous utilisez déjà, et les deux écrans
  affichent le même code à six chiffres. [Fonctionnement de l’association](/how-it-works/pairing/fr).
  {source: docs/sync/pairing-flow.md | Association des appareils}
- **Votre phrase de récupération de 24 mots est le seul moyen de retrouver votre realm si vous perdez tous vos appareils.** Personne d’autre n’en détient de copie, pas même nous.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A9 et invariant I7}

## Votre realm {#realm}

Tout ce que Tenshu stocke pour vous vit dans un espace privé appelé votre *realm*. Votre realm
n’est pas un compte sur notre serveur : c’est un ensemble de clés, et les appareils qui les
détiennent.

- **Votre realm est défini par une paire de clés dérivée de votre phrase de récupération.** Son identifiant est un hachage de cette clé publique : c’est donc la phrase qui fait le realm, et non tel ou tel appareil.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Révocation d’admission §5b.1, ce qu’est l’identité maîtresse}
- **Chaque appareil a sa propre clé de signature, et chaque modification qu’il synchronise est
  signée.** Vos autres appareils vérifient cette signature, si bien qu’une modification inventée
  ou altérée par le serveur est rejetée.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A4 et invariants I2 et I3}

## Ce qui est chiffré {#what-is-encrypted}

| Données | Exemples | Qui peut les lire |
|---|---|---|
| Ce que vous gardez dans votre realm | Fichiers, photos, entraînements, lieux, agendas, contacts | Vos appareils |
| Ce que vos appareils produisent à partir de ces données | Miniatures et aperçus | Vos appareils |
| Ce que vos appareils disent d’eux-mêmes | Noms d’appareils, réglages synchronisés entre appareils | Vos appareils |
| Ce que vous partagez | Un dossier partagé, un lien de partage | Vos appareils, ainsi que les personnes avec qui vous l’avez partagé, ou le lien de partage |

- **Tout ce que vos applis Tenshu stockent dans votre realm est chiffré sur votre appareil,**
  quelle que soit l’appli qui l’a stocké. Ces données restent chiffrées sur nos serveurs et au repos sur vos
  appareils.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A5 (données utilisateur)}
- **Ce que vos appareils produisent à partir de vos données est chiffré comme les données elles-mêmes.** Une
  miniature, par exemple, se synchronise avec vos autres appareils à l’intérieur des données
  chiffrées auxquelles elle appartient.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A5, avenant sur les miniatures synchronisées}
- **Les noms d’appareils se trouvent eux aussi à l’intérieur de données chiffrées.** Notre serveur voit combien
  d’appareils vous avez, pas comment ils s’appellent.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A6 (métadonnées)}
- **Le partage donne accès à ce que vous partagez, et à rien d’autre.** Un dossier partagé a ses
  propres clés, détenues par les appareils de ses membres ; un lien de partage porte sa clé dans le
  lien. Le fonctionnement de chacun, et ce que notre serveur conserve pour cela, sont décrits sur
  la [page d’assistance de Tenshu Drive](/apps/drive/support).
  {source: docs/proposals/shared-realm-membership-grant.md | Adhésion aux realms partagés}
  {source: docs/sync/threat-model.md | Modèle de menace, invariant I1, exception des liens de partage}

## Ce que nos serveurs peuvent voir {#what-we-see}

Le chiffrement cache ce que disent vos données. Il ne cache pas que vous utilisez Tenshu. Voici ce
que nos serveurs apprennent pour pouvoir faire leur travail.

- **La quantité de données que vous stockez, et le moment où vos appareils se synchronisent.** Ils voient la taille de chaque
  bloc chiffré, quand il arrive et à quelle fréquence vos appareils se connectent.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A6 (métadonnées)}
- **Le nombre de vos appareils, et leurs clés publiques.** La clé publique d’un appareil
  permet à notre serveur de vérifier qu’une demande de synchronisation vient d’un appareil de
  votre realm.
  {source: docs/sync/threat-model.md | Modèle de menace, actifs A4 et A6}
- **Les adresses IP de vos appareils quand ils se connectent.**
  {source: docs/sync/threat-model.md | Modèle de menace, actif A6, avenant sur les métadonnées d’association}
- **Les schémas de ce trafic.** Qui se synchronise avec qui, et quand, n’est pas caché.
  {source: docs/sync/threat-model.md | Modèle de menace §10, analyse de trafic}
- **Nous ne notons pas votre adresse IP.** Nos serveurs la voient tant qu’une connexion est
  ouverte, et la gardent en mémoire une heure au plus pour limiter le nombre de requêtes par
  adresse. Elle n’entre dans aucun journal de nos serveurs web ni de nos applications, et notre base
  de synchronisation ne stocke aucune adresse IP. Nous n’avons donc aucune trace de l’endroit d’où
  vos appareils se sont connectés, et rien à communiquer à ce sujet. Seule exception : pendant une
  attaque que nos protections habituelles n’arrêtent pas, nous pouvons enregistrer la partie réseau
  des adresses pendant 48 heures au plus. Les détails figurent dans notre
  [politique de confidentialité](/legal/privacy/fr).
  {source: web/apex/support-pages/privacy.ts | Politique de confidentialité, adresses IP et journaux}
- **Si vous payez pour du stockage, notre système de facturation sait qui a payé.** Facturation et
  synchronisation sont des systèmes séparés, et aucun des deux ne peut à lui seul relier votre paiement à
  votre realm. Quelqu’un qui contrôlerait les deux le pourrait.
  {source: docs/sync/threat-model.md | Modèle de menace, invariant I-CB-1}
  {source: docs/proposals/commerce-billing-plane.md | Plan de facturation §6}
- **Les fichiers sont stockés sous un identifiant aléatoire, jamais sous un hachage de leur
  contenu.** Personne ne peut donc tester si vous stockez un fichier précis et connu.
  {source: docs/proposals/file-content-addressing.md | Adressage des fichiers par contenu §3.1}

## Cryptographie {#cryptography}

Tenshu utilise un petit ensemble de briques bien étudiées, les mêmes sur toutes les plateformes.

| Brique | Usage dans Tenshu |
|---|---|
| XChaCha20-Poly1305 | Chiffrer vos données et les clés stockées avec elles |
| X25519 | S’accorder sur une clé commune quand un appareil rejoint le realm, et sceller des données pour un seul destinataire |
| Ed25519 | Signer chaque modification qu’un appareil synchronise |
| HKDF-SHA-256 | Dériver une clé distincte pour chaque usage, chacune avec sa propre étiquette |
| Argon2id | Dériver des clés à partir de votre phrase de récupération et de votre phrase de déverrouillage |
| SHA-256 | Identifiants et contrôles d’intégrité |
| AES-256-GCM | Seulement là où le magasin de clés d’un appareil l’exige |

- **Ce sont les primitives sur lesquelles repose le modèle de menace,** et il le dit : ses
  garanties supposent qu’aucune n’est cassée tant que vos données sont stockées.
  {source: docs/sync/threat-model.md | Modèle de menace §4, hypothèse de confiance TA3}
- **XChaCha20-Poly1305 chiffre et authentifie en une seule étape.** Une modification des données
  chiffrées est détectée et refusée, et non lue comme des données.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A5 et TA3}
- **Argon2id rend chaque essai coûteux.** Il consomme délibérément de la mémoire et du temps, si
  bien qu’essayer des phrases l’une après l’autre est lent.
  {source: docs/sync/threat-model.md | Modèle de menace §8.6, récupération}

## Ordinateurs quantiques {#quantum}

Un ordinateur quantique assez puissant casserait X25519 et Ed25519. Il n’en existe aucun
aujourd’hui. Le risque qui existe dès aujourd’hui, c’est que quelqu’un conserve des données
chiffrées maintenant et les ouvre quand il en existera un.

- **Vos données stockées ne sont pas le point faible.** Elles sont chiffrées avec des clés
  symétriques de 256 bits, qu’un ordinateur quantique affaiblit sans les casser.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Échange de clés post-quantique §1 et §2}
- **La transmission des clés, si.** Quand un appareil rejoint votre realm, ou que vous partagez un dossier, des
  clés sont scellées avec X25519 et passent par notre serveur. Quelqu’un qui en garde une copie
  pourrait l’ouvrir avec un futur ordinateur quantique, et les clés d’un nouvel appareil ouvrent
  tout votre realm. C’est pourquoi nous commençons par corriger l’association.
  {source: docs/sync/threat-model.md | Modèle de menace §10, T-PQ-01}
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Échange de clés post-quantique §2 et §5}
- **Les clés publiées pour le partage et les e-mails sont exposées de la même façon.** Un
  ordinateur quantique peut retrouver leur moitié privée à partir de la publique, et ouvrir ce qui a été scellé à leur intention.
  {source: docs/sync/threat-model.md | Modèle de menace §10, T-PQ-01}
- **Les signatures peuvent attendre.** En falsifier une exige de disposer d’un ordinateur quantique à ce moment-là, il n’y a donc rien à enregistrer aujourd’hui.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Échange de clés post-quantique §6}
- **Ce que nous prévoyons :** sceller les clés en combinant X25519 et ML-KEM-768, la norme post-quantique, pour qu’elles restent sûres tant que l’un des deux tient. L’association vient
  en premier. Il n’y a pas encore de date, et ce que quelqu’un a déjà copié reste exposé.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Échange de clés post-quantique §3, §5 et §7}

## Les clés sur vos appareils {#keys-on-devices}

- **Les clés sont gardées dans le magasin de clés propre à chaque système :** le trousseau sur
  iPhone, iPad et Mac, l’Android Keystore, DPAPI sous Windows et le Secret Service sous Linux.
  {source: docs/sync/threat-model.md | Modèle de menace §4, hypothèse de confiance TA2}
- **Elles ne vont jamais dans la sauvegarde dans le cloud de votre téléphone.** Un nouveau téléphone
  restauré depuis une sauvegarde n’hérite pas de vos clés ; vous l’associez, ou vous saisissez
  votre phrase de récupération.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Révocation d’admission §5b.7}
- **Dans un navigateur, les clés sont protégées par une clé d’accès** et restent dans ce seul
  profil de navigateur. Un autre navigateur rejoint votre realm par association, comme un appareil
  à part entière.
  {source: docs/sync/threat-model.md | Modèle de menace §10, synchronisation dans le navigateur}
- **Aucun mot de passe ne donne vos clés à un nouvel appareil.** Un navigateur, comme tout
  appareil, les obtient auprès de l’un de vos appareils par association, ou à partir de votre phrase de récupération de 24 mots.
  {source: docs/web/architecture.md | Architecture web §4.2 et §4.4}
  {source: docs/sync/pairing-flow.md | Association des appareils}
- **Sous Linux, le magasin de clés n’a pas de verrouillage par appli.** Tout programme lancé dans votre
  session peut demander la clé de Tenshu à un trousseau déverrouillé.
  {source: docs/sync/threat-model.md | Modèle de menace, avenant sur les clés au repos sous Linux}

## Retirer un appareil {#removing-a-device}

- **Retirer un appareil lui coupe l’accès à notre serveur.** Sa prochaine tentative de
  synchronisation est refusée.
  {source: docs/sync/threat-model.md | Modèle de menace §9, invariant I4}
- **Il garde ce qu’il avait déjà.** Tenshu ne rechiffre pas votre realm quand vous retirez un
  appareil, et un appareil retiré détient toujours les clés qu’il a reçues. Ce qui le tient à
  l’écart des nouvelles données, c’est que notre serveur ne lui fournit plus rien.
  {source: docs/sync/threat-model.md | Modèle de menace §8.5, T-K-01}
- **Un appareil qui a votre phrase de récupération ne peut pas être exclu.** La phrase recrée
  toutes les clés, donc un appareil qui la possède peut toujours revenir. Ne la saisissez que sur
  des appareils que vous gardez.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Révocation d’admission §5b.9}
- **Les dossiers partagés avec d’autres personnes fonctionnent autrement.** Retirer un membre
  change la clé du dossier partagé, si bien qu’il ne peut pas lire les modifications suivantes.
  {source: docs/sync/threat-model.md | Modèle de menace §8.5, T-K-01}
  {source: docs/proposals/shared-realm-membership-grant.md | Adhésion aux realms partagés}

## Récupération {#recovery}

- **Votre phrase de récupération compte 24 mots, soit 256 bits d’aléa.** Vos clés en sont
  dérivées ; la saisir sur un nouvel appareil vous rend votre realm.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A9}
- **Personne d’autre ne peut récupérer votre realm.** Si vous perdez tous vos appareils et la
  phrase, vos données sont perdues, et nous ne pouvons pas les récupérer.
  {source: docs/sync/threat-model.md | Modèle de menace, invariant I7}
- **Sauvegardez-la sans tarder.** Lors d’une nouvelle configuration, la phrase s’affiche plus tard, dans **Settings** (Réglages). Tant que vous ne l’avez pas sauvegardée et que vous n’avez pas ajouté de deuxième appareil, perdre cet
  unique appareil, c’est perdre ce qu’il contient.
  {source: docs/sync/threat-model.md | Modèle de menace §10, T-OB-01}

## Ce contre quoi Tenshu ne protège pas {#limits}

- **Un appareil déjà compromis.** Un logiciel malveillant ou une personne disposant d’un accès
  root à votre appareil voit ce que vous voyez.
  {source: docs/sync/threat-model.md | Modèle de menace §10, hors périmètre}
- **L’analyse de trafic.** Comme indiqué plus haut : quand vos appareils se synchronisent, et avec
  qui, est visible.
  {source: docs/sync/threat-model.md | Modèle de menace §10, hors périmètre}
- **Le déverrouillage sous la contrainte.** Il n’existe pas de phrase de déverrouillage sous contrainte.
  {source: docs/sync/threat-model.md | Modèle de menace §10, hors périmètre}
- **Un refus de service de notre serveur.** Il ne peut ni lire ni falsifier vos données, mais il
  peut cesser de vous les fournir.
  {source: docs/sync/threat-model.md | Modèle de menace §10, hors périmètre}
- **Une appli altérée.** Tenshu compte sur les boutiques d’applis et les installateurs signés
  pour vous fournir la vraie appli. Si vous téléchargez directement l’appli Android, vérifiez, lors de la première installation, l’empreinte publiée du certificat.
  {source: docs/sync/threat-model.md | Modèle de menace §4, hypothèse de confiance TA4}

## Pour aller plus loin {#read-more}

- [Fonctionnement de l’association](/how-it-works/pairing/fr), étape par étape.
  {source: docs/sync/pairing-flow.md | Association des appareils}
- [Tenshu comparé](/how-it-works/compare/fr) à d’autres services cloud chiffrés.
  {source: docs/proposals/store-presence-and-support-pages.md | Présence en boutique §4.10, la page de comparaison}
- Le modèle de menace complet : chaque actif, chaque attaquant et chaque risque accepté.
  {source: docs/sync/threat-model.md | Modèle de menace}
