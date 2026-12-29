---
# Tenshu comparé, French: a translation of en.md (support-pages/howItWorks.ts).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# ⚠⚠ Same statements and sources as en.md, never more: each claim about a service says no more
# than that service's page (store-presence-and-support-pages.md §4.10). Re-check with en.md and
# move `checked:` together. No em dash.
lang: fr
reviewed: false
title: Tenshu comparé à d’autres services cloud chiffrés
description: Tenshu face à Apple iCloud, Google, Proton Drive et Ente : chiffrement par défaut, ce que chaque fournisseur dit pouvoir voir, ajout d’un appareil, récupération, audits et cryptographie, chaque affirmation renvoyant à la page du fournisseur.
heading: Tenshu comparé
checked: 2026-12-15
---

Tenshu n’est pas le seul service qui chiffre vos fichiers avant qu’ils n’atteignent un serveur.
Cette page le met en regard d’Apple iCloud et de Google, que la plupart des gens utilisent
aujourd’hui, et de Proton Drive et Ente, qui chiffrent eux aussi de bout en bout. Chaque
affirmation sur un autre service renvoie à la page de ce service et n’en dit pas plus qu’elle. Les
services évoluent, leurs pages font donc foi. Si quelque chose ici n’est plus à jour, écrivez à
[support@tenshu.app](mailto:support@tenshu.app) et nous le corrigerons. Certaines des pages citées sont en anglais.

Pour le fonctionnement de Tenshu lui-même, consultez [Fonctionnement de Tenshu](/how-it-works/fr).

## Chiffrement de bout en bout par défaut {#by-default}

- **Tenshu :** tout ce qui est dans votre realm est chiffré de bout en bout, sans rien à activer.
  {source: docs/sync/threat-model.md | Modèle de menace de Tenshu, invariant I1}
- **Apple iCloud :** la protection standard des données est le réglage par défaut. Avec elle,
  Apple garde les clés d’iCloud Drive et de Photos et peut déchiffrer ces données. La protection
  avancée des données, un réglage facultatif, les chiffre de bout en bout.
  {source: https://support.apple.com/en-us/102651 | Apple : présentation de la sécurité des données iCloud}
- **Apple iCloud au Royaume-Uni :** Apple indique que les utilisateurs qui n’avaient pas déjà
  activé la protection avancée des données ne peuvent plus le faire.
  {source: https://support.apple.com/en-us/122234 | Apple : protection avancée des données au Royaume-Uni}
- **Proton Drive :** chaque fichier envoyé est chiffré par défaut, et les noms de fichiers et de
  dossiers le sont aussi.
  {source: https://proton.me/drive/security | Proton Drive : sécurité}
  {source: https://proton.me/support/drive | Proton Drive : assistance}
- **Ente :** sa page d’architecture décrit les fichiers et leurs métadonnées comme chiffrés.
  {source: https://ente.com/architecture | Ente : architecture}
- **Google Drive et Google Photos :** les pages d’aide de Google décrivent vos données comme
  chiffrées pendant leur transfert entre votre appareil et les centres de données de Google. Elles
  ne décrivent pas Drive ni Photos comme chiffrés de bout en bout.
  {source: https://support.google.com/android/answer/2819582 | Google : sauvegarder votre appareil Android}
  {source: https://support.google.com/drive/answer/141702 | Google Drive : sécurité}
- **Sauvegardes Android de Google :** une partie des données sauvegardées est chiffrée de bout en
  bout avec le verrouillage d’écran de votre appareil. Google précise que les photos et vidéos de
  Google Photos ne le sont pas.
  {source: https://support.google.com/android/answer/2819582 | Google : sauvegarder votre appareil Android}

## Ce que le fournisseur dit pouvoir voir {#what-they-see}

- **Tenshu :** la taille et l’horodatage des blocs chiffrés, le nombre de vos appareils et leurs
  clés publiques, ainsi que leurs adresses IP. Les noms de fichiers et d’appareils sont chiffrés.
  {source: docs/sync/threat-model.md | Modèle de menace de Tenshu, actifs A5 et A6}
- **Apple iCloud, protection avancée des données activée :** pour iCloud Drive, restent chiffrés
  avec des clés stockées par Apple, entre autres, les sommes de contrôle du contenu et du nom du
  fichier, le type de fichier, ses dates de création, de modification et d’ouverture, sa taille et
  le fait qu’il soit marqué ou non comme favori.
  {source: https://support.apple.com/en-us/102651 | Apple : présentation de la sécurité des données iCloud}
- **Proton Drive :** la taille des fichiers chiffrés, les dates de création et de modification,
  les autorisations et le nom d’utilisateur qui a créé ou envoyé un fichier.
  {source: https://proton.me/drive/privacy-policy | Proton Drive : politique de confidentialité}
- **Ente :** sa page d’architecture indique que votre clé publique est stockée en clair. Elle ne
  liste pas d’autres métadonnées que ses serveurs peuvent voir.
  {source: https://ente.com/architecture | Ente : architecture}
- **Google :** ses règles de confidentialité indiquent que Google analyse vos contenus pour
  détecter les abus tels que le spam, les logiciels malveillants et les contenus illégaux, et
  utilise des systèmes automatisés qui analysent vos contenus pour fournir des fonctionnalités.
  {source: https://policies.google.com/privacy | Google : règles de confidentialité}

## Ajouter un nouvel appareil {#new-device}

- **Tenshu :** un appareil que vous utilisez déjà approuve le nouveau, et les deux affichent le
  même code à six chiffres. Aucun mot de passe ne donne vos clés à un nouvel appareil : il les obtient par association, ou à partir de votre phrase de récupération.
  {source: docs/sync/pairing-flow.md | Tenshu : association des appareils}
  {source: docs/web/architecture.md | Tenshu : architecture web §4.4}
- **Google :** quand vous ajoutez votre compte Google à un nouveau téléphone Android, vous pouvez
  restaurer ce que vous avez sauvegardé pour ce compte.
  {source: https://support.google.com/android/answer/2819582 | Google : sauvegarder votre appareil Android}
- **Ente :** une fois votre adresse e-mail vérifiée, les serveurs d’Ente renvoient votre clé
  maîtresse chiffrée, et votre mot de passe la déchiffre sur le nouvel appareil.
  {source: https://ente.com/architecture | Ente : architecture}
- Les pages d’Apple et de Proton citées plus haut ne décrivent pas cette étape.
  {source: https://support.apple.com/en-us/102651 | Apple : présentation de la sécurité des données iCloud}
  {source: https://proton.me/drive/security | Proton Drive : sécurité}

## Récupération {#recovery}

- **Tenshu :** une phrase de récupération de 24 mots. Personne d’autre n’en a de copie ; sans
  elle et sans vos appareils, vos données ne peuvent pas être récupérées.
  {source: docs/sync/threat-model.md | Modèle de menace de Tenshu, actif A9 et invariant I7}
- **Apple iCloud, avec la protection avancée des données :** avant de l’activer, vous configurez
  au moins un contact de récupération ou une clé de secours de 28 caractères.
  {source: https://support.apple.com/en-us/102651 | Apple : présentation de la sécurité des données iCloud}
  {source: https://support.apple.com/en-us/108756 | Apple : activer la protection avancée des données}
- **Google :** une adresse e-mail de récupération vous aide à retrouver l’accès à votre compte, et Google
  peut y envoyer un code de validation.
  {source: https://support.google.com/accounts/answer/7299973 | Google : conseils pour récupérer un compte}
- **Ente :** génère une clé de récupération à l’inscription.
  {source: https://ente.com/architecture | Ente : architecture}

## Audits et code source {#audits}

- **Tenshu :** le modèle de menace et les documents de conception sont publics. Ils ne renvoient à aucun rapport d’audit indépendant.
  {source: docs/sync/threat-model.md | Modèle de menace de Tenshu}
- **Proton Drive :** indique avoir été audité par Securitum, publie ses rapports d’audit et
  publie le code source de ses applis.
  {source: https://proton.me/drive/security | Proton Drive : sécurité}
  {source: https://proton.me/community/open-source | Proton : code source et audits}
- **Ente :** son architecture et son code source ont été audités par Cure53 avec Symbolic
  Software, et le rapport est publié. Sa page d’architecture renvoie à son code source.
  {source: https://ente.com/blog/cryptography-audit/ | Ente : audit de cryptographie}
  {source: https://ente.com/architecture | Ente : architecture}

## Cryptographie {#cryptography}

- **Tenshu :** XChaCha20-Poly1305, X25519, Ed25519, HKDF-SHA-256 et Argon2id.
  {source: docs/sync/threat-model.md | Modèle de menace de Tenshu, hypothèse de confiance TA3}
- **Proton Drive :** la norme OpenPGP, avec une cryptographie sur courbes elliptiques (Curve25519).
  {source: https://proton.me/drive/security | Proton Drive : sécurité}
- **Ente :** libsodium, avec Argon2id, XChaCha20-Poly1305, XSalsa20-Poly1305 et X25519.
  {source: https://ente.com/architecture | Ente : architecture}
