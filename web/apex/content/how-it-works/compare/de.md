---
# Tenshu im Vergleich, German: a translation of en.md (support-pages/howItWorks.ts).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# ⚠⚠ Same statements and sources as en.md, never more: each claim about a service says no more
# than that service's page (store-presence-and-support-pages.md §4.10). Re-check with en.md and
# move `checked:` together. No em dash.
lang: de
reviewed: false
title: Tenshu im Vergleich mit anderen verschlüsselten Cloud-Diensten
description: Tenshu neben Apple iCloud, Google, Proton Drive und Ente: Verschlüsselung als Standard, was der Anbieter nach eigenen Angaben sehen kann, ein Gerät hinzufügen, Wiederherstellung, Audits und Kryptografie, jede Aussage mit der eigenen Seite des Anbieters verlinkt.
heading: Tenshu im Vergleich
checked: 2026-12-15
---

Tenshu ist nicht der einzige Dienst, der deine Dateien verschlüsselt, bevor sie einen Server
erreichen. Diese Seite stellt Tenshu neben Apple iCloud und Google, die die meisten heute nutzen,
und neben Proton Drive und Ente, die ebenfalls Ende-zu-Ende-Verschlüsselung bieten. Jede Aussage über einen
anderen Dienst verlinkt auf dessen eigene Seite und sagt nicht mehr als diese. Dienste ändern
sich, deshalb sind ihre Seiten maßgeblich. Ist hier etwas veraltet, schreib an
[support@tenshu.app](mailto:support@tenshu.app), und wir korrigieren es. Die verlinkten Seiten
sind teils auf Englisch.

Wie Tenshu selbst funktioniert, steht unter [So funktioniert Tenshu](/how-it-works/de).

## Ende-zu-Ende-Verschlüsselung als Standard {#by-default}

- **Tenshu:** Alles in deinem Realm ist Ende-zu-Ende-verschlüsselt, ohne dass du etwas einschalten
  musst.
  {source: docs/sync/threat-model.md | Tenshu-Bedrohungsmodell, Invariante I1}
- **Apple iCloud:** Voreingestellt ist der Standard-Datenschutz. Dabei verwahrt Apple die Schlüssel für
  iCloud Drive und Fotos und kann diese Daten entschlüsseln. Der erweiterte Datenschutz, eine
  optionale Einstellung, verschlüsselt sie Ende-zu-Ende.
  {source: https://support.apple.com/en-us/102651 | Apple: Übersicht zur iCloud-Datensicherheit}
- **Apple iCloud im Vereinigten Königreich:** Laut Apple können Nutzer, die den erweiterten
  Datenschutz nicht bereits eingeschaltet hatten, ihn nicht mehr einschalten.
  {source: https://support.apple.com/en-us/122234 | Apple: erweiterter Datenschutz im Vereinigten Königreich}
- **Proton Drive:** Jede hochgeladene Datei ist standardmäßig verschlüsselt, Datei- und
  Ordnernamen ebenfalls.
  {source: https://proton.me/drive/security | Proton Drive: Sicherheit}
  {source: https://proton.me/support/drive | Proton Drive: Support}
- **Ente:** Die Architekturseite von Ente beschreibt Dateien und ihre Metadaten als verschlüsselt.
  {source: https://ente.com/architecture | Ente: Architektur}
- **Google Drive und Google Fotos:** Googles Hilfeseiten beschreiben deine Daten als verschlüsselt,
  während sie zwischen deinem Gerät und Googles Rechenzentren übertragen werden. Sie beschreiben
  Drive oder Fotos nicht als Ende-zu-Ende-verschlüsselt.
  {source: https://support.google.com/android/answer/2819582 | Google: Android-Gerät sichern}
  {source: https://support.google.com/drive/answer/141702 | Google Drive: Sicherheit}
- **Android-Backups von Google:** Ein Teil der gesicherten Daten ist mit der Displaysperre deines
  Geräts Ende-zu-Ende-verschlüsselt. Google weist darauf hin, dass Fotos und Videos in Google Fotos
  es nicht sind.
  {source: https://support.google.com/android/answer/2819582 | Google: Android-Gerät sichern}

## Was der Anbieter nach eigenen Angaben sehen kann {#what-they-see}

- **Tenshu:** Größe und Zeitpunkt verschlüsselter Blöcke, wie viele Geräte du hast und ihre
  öffentlichen Schlüssel sowie ihre IP-Adressen. Datei- und Gerätenamen sind verschlüsselt.
  {source: docs/sync/threat-model.md | Tenshu-Bedrohungsmodell, Assets A5 und A6}
- **Apple iCloud mit eingeschaltetem erweitertem Datenschutz:** Für iCloud Drive bleibt unter anderem Folgendes mit Schlüsseln verschlüsselt, die Apple speichert: Prüfsummen des Dateiinhalts und des Dateinamens, der Dateityp, wann die Datei erstellt, geändert und geöffnet wurde, ihre Größe und ob sie ein Favorit ist.
  {source: https://support.apple.com/en-us/102651 | Apple: Übersicht zur iCloud-Datensicherheit}
- **Proton Drive:** die Größe verschlüsselter Dateien, Erstellungs- und Änderungszeiten,
  Berechtigungen und der Benutzername, der eine Datei erstellt oder hochgeladen hat.
  {source: https://proton.me/drive/privacy-policy | Proton Drive: Datenschutzerklärung}
- **Ente:** Laut der Architekturseite von Ente wird dein öffentlicher Schlüssel im Klartext gespeichert. Weitere Metadaten, die die Server von Ente sehen können, führt sie nicht auf.
  {source: https://ente.com/architecture | Ente: Architektur}
- **Google:** Laut Googles Datenschutzerklärung analysiert Google deine Inhalte, um Missbrauch
  wie Spam, Schadsoftware und illegale Inhalte zu erkennen, und automatisierte Systeme nutzt, die
  deine Inhalte analysieren, um Funktionen bereitzustellen.
  {source: https://policies.google.com/privacy | Google: Datenschutzerklärung}

## Ein neues Gerät hinzufügen {#new-device}

- **Tenshu:** Ein Gerät, das du schon nutzt, bestätigt das neue, und beide zeigen denselben
  sechsstelligen Code. Kein Passwort verschafft einem neuen Gerät deine Schlüssel: Es bekommt sie
  durch Koppeln oder aus deiner Wiederherstellungsphrase.
  {source: docs/sync/pairing-flow.md | Tenshu: Ablauf der Gerätekopplung}
  {source: docs/web/architecture.md | Tenshu: Web-Architektur §4.4}
- **Google:** Fügst du dein Google-Konto einem neuen Android-Telefon hinzu, kannst du
  wiederherstellen, was du für dieses Konto gesichert hast.
  {source: https://support.google.com/android/answer/2819582 | Google: Android-Gerät sichern}
- **Ente:** Nachdem du deine E-Mail-Adresse bestätigt hast, geben die Server von Ente deinen
  verschlüsselten Hauptschlüssel zurück, und dein Passwort entschlüsselt ihn auf dem neuen Gerät.
  {source: https://ente.com/architecture | Ente: Architektur}
- Die oben verlinkten Seiten von Apple und Proton beschreiben diesen Schritt nicht.
  {source: https://support.apple.com/en-us/102651 | Apple: Übersicht zur iCloud-Datensicherheit}
  {source: https://proton.me/drive/security | Proton Drive: Sicherheit}

## Wiederherstellung {#recovery}

- **Tenshu:** eine Wiederherstellungsphrase aus 24 Wörtern. Niemand sonst hat eine Kopie; ohne sie
  und ohne deine Geräte lassen sich deine Daten nicht wiederherstellen.
  {source: docs/sync/threat-model.md | Tenshu-Bedrohungsmodell, Asset A9 und Invariante I7}
- **Apple iCloud mit erweitertem Datenschutz:** Bevor du ihn einschaltest, richtest du mindestens
  einen Wiederherstellungskontakt oder einen 28-stelligen Wiederherstellungsschlüssel ein.
  {source: https://support.apple.com/en-us/102651 | Apple: Übersicht zur iCloud-Datensicherheit}
  {source: https://support.apple.com/en-us/108756 | Apple: erweiterten Datenschutz einschalten}
- **Google:** Eine Wiederherstellungs-E-Mail-Adresse hilft dir, wieder in dein Konto zu kommen, und
  Google kann einen Bestätigungscode an sie schicken.
  {source: https://support.google.com/accounts/answer/7299973 | Google: Tipps zur Kontowiederherstellung}
- **Ente:** erzeugt bei der Registrierung einen Wiederherstellungsschlüssel.
  {source: https://ente.com/architecture | Ente: Architektur}

## Audits und Quellcode {#audits}

- **Tenshu:** Das Bedrohungsmodell und die Designdokumente sind öffentlich. Ein unabhängiger
  Auditbericht ist dort nicht verlinkt.
  {source: docs/sync/threat-model.md | Tenshu-Bedrohungsmodell}
- **Proton Drive:** gibt an, von Securitum auditiert worden zu sein, veröffentlicht seine
  Auditberichte und den Quellcode seiner Apps.
  {source: https://proton.me/drive/security | Proton Drive: Sicherheit}
  {source: https://proton.me/community/open-source | Proton: Quellcode und Audits}
- **Ente:** Architektur und Quellcode wurden von Cure53 mit Symbolic Software auditiert, und der
  Bericht ist veröffentlicht. Die Architekturseite von Ente verlinkt auf den Quellcode.
  {source: https://ente.com/blog/cryptography-audit/ | Ente: Kryptografie-Audit}
  {source: https://ente.com/architecture | Ente: Architektur}

## Kryptografie {#cryptography}

- **Tenshu:** XChaCha20-Poly1305, X25519, Ed25519, HKDF-SHA-256 und Argon2id.
  {source: docs/sync/threat-model.md | Tenshu-Bedrohungsmodell, Vertrauensannahme TA3}
- **Proton Drive:** der OpenPGP-Standard mit Elliptische-Kurven-Kryptografie über Curve25519.
  {source: https://proton.me/drive/security | Proton Drive: Sicherheit}
- **Ente:** libsodium mit Argon2id, XChaCha20-Poly1305, XSalsa20-Poly1305 und X25519.
  {source: https://ente.com/architecture | Ente: Architektur}
