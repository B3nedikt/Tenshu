---
# Fonctionnement de l'association, French: a translation of en.md (support-pages/howItWorks.ts).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# Same sections, sources and links as en.md. Name no competitor (D6), no em dash.
lang: fr
reviewed: false
title: Fonctionnement de l’association : ajouter un appareil à Tenshu
description: Comment un nouvel appareil rejoint votre realm Tenshu : le QR code, le code à six chiffres que vous comparez, ce que notre serveur voit pendant l’association et ce que reçoit le nouvel appareil.
heading: Fonctionnement de l’association
---

L’ajout d’un appareil à Tenshu s’appelle l’*association*. Vos clés passent d’un appareil que vous utilisez déjà au nouveau, en transitant par notre serveur, sans que notre serveur puisse jamais les lire. Cette
page explique comment. Pour une vue d’ensemble, consultez [Fonctionnement de Tenshu](/how-it-works/fr).

## En bref {#in-short}

- **Un appareil affiche un QR code, l’autre le scanne.** Le QR code contient une clé publique à usage unique et un secret à usage unique : 128 bits aléatoires issus du générateur de nombres aléatoires sécurisé de votre appareil. Le secret n’atteint jamais notre serveur.
  {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 1}
- **Les deux appareils affichent le même code à six chiffres, et vous comparez les deux.** Cela protège contre les attaques de l’homme du milieu (man-in-the-middle) : s’ils sont identiques, personne ne s’est interposé, pas même notre serveur. Vous approuvez ensuite le nouvel appareil
  sur celui que vous utilisez déjà.
  {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 3}
  {source: docs/sync/threat-model.md | Modèle de menace §4, hypothèse de confiance TA5}
- **Vos clés sont transmises chiffrées, lisibles par le seul nouvel appareil.** Notre serveur transmet des données
  qu’il ne peut pas lire, et les oublie en quelques minutes.
  {source: docs/sync/pairing-flow.md | Association des appareils §5, principales garanties}

## Étape par étape {#step-by-step}

1. **Votre appareil actuel crée une paire de clés à usage unique et un secret.** Il affiche les
   deux sous forme de QR code. La moitié privée n’existe qu’en mémoire, et seulement tant que
   l’écran d’association est ouvert.
   {source: docs/sync/pairing-flow.md | Association des appareils §2 et §3, étape 1}
2. **Le nouvel appareil scanne le code et crée sa propre paire de clés à usage unique.** Il envoie
   à notre serveur ses clés publiques, son nom chiffré avec une clé dérivée du secret, et un
   hachage du secret, jamais le secret lui-même.
   {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 2}
3. **Les deux appareils calculent une clé commune avec X25519.** Chacun en dérive le code à six
   chiffres. Le code prend aussi en compte la clé de signature, l’identifiant et le nom du nouvel appareil,
   si bien que modifier l’un d’eux change le code.
   {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 3, SAS v2}
4. **Vous comparez les codes et approuvez.** Votre appareil actuel affiche le nom du nouvel
   appareil et le code, et approuve exactement l’appareil pour lequel ce code a été calculé, même
   si une autre demande arrive ensuite.
   {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 3}
   {source: docs/sync/threat-model.md | Modèle de menace §8.1, T-P-14}
5. **Votre appareil actuel chiffre les clés du realm avec la clé commune et les envoie.** Le
   nouvel appareil les déchiffre, signe sa propre entrée dans votre liste d’appareils et commence
   à se synchroniser.
   {source: docs/sync/pairing-flow.md | Association des appareils §3, étapes 3 à 5}

## Contre quoi protège le code à six chiffres {#the-code}

- **Un serveur qui substitue ses propres clés.** Pour lire vos clés, un intermédiaire devrait
  remplacer la clé publique du nouvel appareil par la sienne. Vos deux appareils calculeraient
  alors des codes différents, et vous verriez la différence avant d’approuver.
  {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 3, SAS v2}
- **Un serveur qui renomme l’appareil.** Le nom que vous approuvez fait partie du code ; un nom
  modifié change donc le code.
  {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 3, SAS v2}
- **Quelqu’un qui a photographié le QR code plus tôt.** Fermer l’écran d’association détruit ses
  clés ; un ancien QR code ne peut donc pas terminer une association.
  {source: docs/sync/pairing-flow.md | Association des appareils §5, isolation des sessions}
- **Encore faut-il regarder.** Le code n’aide que si vous vérifiez que les deux écrans
  affichent les mêmes chiffres.
  {source: docs/sync/threat-model.md | Modèle de menace §4, hypothèse de confiance TA5}

## Ce que voit notre serveur {#what-we-see}

- **Un hachage du secret,** pour mettre en relation les deux appareils, jamais le secret.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A6, avenant sur les métadonnées d’association}
- **L’identifiant et les clés publiques du nouvel appareil,** qu’il conserve de toute façon une
  fois l’appareil ajouté.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A6, avenant sur les métadonnées d’association}
- **Le nom de l’appareil uniquement sous forme chiffrée,** complété par du remplissage pour que sa longueur en révèle peu.
  {source: docs/sync/threat-model.md | Modèle de menace, actif A6, avenant sur les métadonnées d’association}
- **Le moment où cela se produit, et les adresses IP d’origine.**
  {source: docs/sync/threat-model.md | Modèle de menace, actif A6, avenant sur les métadonnées d’association}
- **Rien bien longtemps.** Il conserve une demande d’association et sa réponse pendant 7 minutes.
  Un nouvel appareil qui n’a rien reçu au bout de 5 minutes abandonne, et vous recommencez.
  {source: docs/sync/pairing-flow.md | Association des appareils §3, étape 2, et §6, délais}

## Ce que reçoit le nouvel appareil {#what-it-receives}

- **Les clés pour lire et écrire dans votre realm.** Avec elles, il lit ce que contient votre
  realm et se synchronise comme vos autres appareils.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Révocation d’admission §5b.1}
- **Pas votre phrase de récupération.** Un appareil associé ne reçoit jamais la clé maîtresse de
  votre realm. Seule la saisie de la phrase permet à un appareil de recréer toutes les clés.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Révocation d’admission §5b.1 et §5b.4}
- **Il peut être retiré plus tard.** Le retirer lui coupe l’accès à notre serveur ; ce qu’il a
  déjà synchronisé, il le garde. [Retirer un appareil](/how-it-works/fr#removing-a-device).
  {source: docs/sync/threat-model.md | Modèle de menace §8.5, T-K-01}

## Ajouter un navigateur {#adding-a-browser}

- **Le navigateur affiche le QR code, et votre téléphone le scanne.** Un navigateur tout neuf ne
  sait encore rien de votre realm et ne peut donc pas produire le genre de code qu’affiche un
  téléphone. Le sens est inversé, la cryptographie est la même. 
  {source: docs/sync/pairing-flow.md | Association des appareils §2 et §4, flux d’offre}
- **Ici, le navigateur affiche son code après votre approbation.** Scanner le QR code du navigateur
  est ce qui lie votre téléphone à la clé de ce navigateur ; le code confirme ensuite que les clés
  sont arrivées là où vous le vouliez.
  {source: docs/sync/pairing-flow.md | Association des appareils §4.5, moment du code}
