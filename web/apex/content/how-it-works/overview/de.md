---
# So funktioniert Tenshu, German: a translation of en.md (support-pages/howItWorks.ts).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# Same sections, sources and links as en.md (howItWorks.test.ts); terms as on the German support
# pages (Realm, Wiederherstellungsphrase, Bestätigungscode, koppeln). No em dash.
lang: de
reviewed: false
title: So funktioniert Tenshu: Verschlüsselung, Schlüssel und Geräte
description: Wie Tenshu deine Daten verschlüsselt, was unsere Server sehen können und was nicht, welche Kryptografie Tenshu nutzt und warum, wie Geräte hinzukommen und entfernt werden und wovor Tenshu nicht schützt.
heading: So funktioniert Tenshu
---

Diese Seite ist für alle, die wissen wollen, was unter der Haube passiert. Jede Aussage verlinkt auf das Designdokument dahinter, damit du sie prüfen kannst, und die Grenzen stehen ebenfalls hier,
nicht im Kleingedruckten.

## Kurz gesagt {#short-version}

- **Deine Geräte verschlüsseln alle deine Daten, bevor sie das Gerät verlassen.** Die Server von Tenshu speichern und
  übertragen nur verschlüsselte Daten, und nur deine Geräte haben die Schlüssel, um sie zu lesen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Invariante I1}
  {source: AGENTS.md | House Rule 1: Das Relay sieht nur verschlüsselte Daten}
- **Wir haben Tenshu unter der Annahme gebaut, dass unser eigener Server gehackt, unter Druck
  gesetzt oder unehrlich sein könnte.** Das Protokoll vertraut ihm nicht, und die Verschlüsselung auf deinen
  Geräten muss auch dann halten, wenn die Verbindung zu ihm abgehört wird.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §2, grundlegende Sicherheitshaltung}
- **Ein neues Gerät bekommt deine Schlüssel von einem deiner Geräte oder aus deiner
  Wiederherstellungsphrase.** Du bestätigst es auf einem Gerät, das du schon nutzt, und beide
  Bildschirme zeigen denselben sechsstelligen Code. [So funktioniert das Koppeln](/how-it-works/pairing/de).
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung}
- **Deine Wiederherstellungsphrase aus 24 Wörtern ist der einzige Weg zurück, wenn du alle Geräte
  verlierst.** Niemand sonst hat eine Kopie, auch wir nicht.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A9 und Invariante I7}

## Dein Realm {#realm}

Alles, was Tenshu für dich speichert, liegt in einem privaten Bereich, deinem *Realm*. Dein Realm
ist kein Konto auf unserem Server: Es ist ein Satz Schlüssel und die Geräte, die sie haben.

- **Dein Realm wird durch ein Schlüsselpaar bestimmt, das aus deiner Wiederherstellungsphrase
  abgeleitet ist.** Seine Kennung ist ein Hash dieses öffentlichen Schlüssels. Die Phrase ist also
  das Realm, nicht ein einzelnes Gerät.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Widerruf der Zulassung §5b.1, was die Hauptidentität ist}
- **Jedes Gerät hat einen eigenen Signaturschlüssel, und jede Änderung, die es synchronisiert, ist
  signiert.** Deine anderen Geräte prüfen diese Signatur. Eine Änderung, die der Server erfunden
  oder verändert hat, wird abgewiesen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A4 und Invarianten I2 und I3}

## Was verschlüsselt ist {#what-is-encrypted}

| Was | Beispiele | Wer es lesen kann |
|---|---|---|
| Was du in deinem Realm aufbewahrst | Dateien, Fotos, Trainings, Orte, Kalender, Kontakte | Deine Geräte |
| Was deine Geräte daraus erzeugen | Vorschaubilder und Vorschauen | Deine Geräte |
| Was deine Geräte über sich selbst sagen | Gerätenamen, zwischen Geräten synchronisierte Einstellungen | Deine Geräte |
| Was du teilst | Ein geteilter Ordner, ein Freigabelink | Deine Geräte und die Personen, mit denen du es geteilt hast, oder der Link, über den du es geteilt hast |

- **Alles, was deine Tenshu-Apps in deinem Realm speichern, wird auf deinem Gerät verschlüsselt,**
  egal welche App es gespeichert hat. Es bleibt verschlüsselt, auf unseren Servern ebenso wie im Speicher deiner Geräte.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A5 (Nutzerdaten)}
- **Was deine Geräte aus deinen Daten erzeugen, ist verschlüsselt wie die Daten selbst.** Ein
  Vorschaubild zum Beispiel wird innerhalb der verschlüsselten Daten, zu denen es gehört, mit
  deinen anderen Geräten synchronisiert.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A5, Nachtrag zu synchronisierten Vorschaubildern}
- **Auch Gerätenamen liegen in verschlüsselten Daten.** Unser Server sieht, wie viele Geräte du
  hast, aber nicht, wie sie heißen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A6 (Metadaten)}
- **Teilen gibt Zugriff auf das Geteilte und auf nichts sonst.** Ein geteilter Ordner hat eigene
  Schlüssel, die auf den Geräten seiner Mitglieder liegen; bei einem Freigabelink steckt der Schlüssel im Link selbst. Wie beides funktioniert und was unser Server dafür aufbewahrt, steht auf der
  [Support-Seite von Tenshu Drive](/apps/drive/support).
  {source: docs/proposals/shared-realm-membership-grant.md | Mitgliedschaft in geteilten Realms}
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Invariante I1, Ausnahme für Freigabelinks}

## Was unsere Server sehen können {#what-we-see}

Verschlüsselung verbirgt, was in deinen Daten steht. Sie verbirgt nicht, dass du Tenshu nutzt.
Folgendes erfahren unsere Server, damit sie ihre Arbeit tun können.

- **Wie viel du speicherst und wann deine Geräte synchronisieren.** Sie sehen die Größe jedes
  verschlüsselten Blocks, wann er ankommt und wie oft sich deine Geräte verbinden.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A6 (Metadaten)}
- **Wie viele Geräte du hast und ihre öffentlichen Schlüssel.** Mit dem öffentlichen Schlüssel
  eines Geräts prüft unser Server, dass eine Synchronisierungsanfrage von einem Gerät in deinem
  Realm kommt.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Assets A4 und A6}
- **Die IP-Adressen deiner Geräte, wenn sie sich verbinden.**
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A6, Nachtrag zu Kopplungs-Metadaten}
- **Muster in diesem Datenverkehr.** Wer mit wem synchronisiert und wann, ist nicht verborgen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, Verkehrsanalyse}
- **Deine IP-Adresse schreiben wir nicht auf.** Unsere Server sehen sie, solange eine Verbindung
  besteht, und halten sie höchstens eine Stunde im Arbeitsspeicher, um die Zahl der Anfragen pro
  Adresse zu begrenzen. In die Protokolle unserer Webserver und Anwendungen gelangt sie nicht, und
  unsere Synchronisierungsdatenbank speichert keine IP-Adressen. Wir haben also keine Aufzeichnung
  darüber, von wo sich deine Geräte verbunden haben, und können dazu nichts herausgeben. Die einzige
  Ausnahme: Während eines Angriffs, den unsere üblichen Schutzmaßnahmen nicht abwehren, können wir
  höchstens 48 Stunden lang den Netzanteil der Adressen aufzeichnen. Einzelheiten stehen in unserer
  [Datenschutzerklärung](/legal/privacy/de).
  {source: web/apex/support-pages/privacy.ts | Datenschutzerklärung, IP-Adressen und Protokolle}
- **Wenn du für Speicherplatz zahlst, weiß unser Abrechnungssystem, wer gezahlt hat.** Abrechnung und
  Synchronisierung sind getrennte Systeme, und keines kann deine Zahlung allein mit deinem Realm
  verknüpfen. Wer beide kontrollierte, könnte es.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Invariante I-CB-1}
  {source: docs/proposals/commerce-billing-plane.md | Abrechnungsebene §6}
- **Dateien werden unter einer zufälligen Kennung gespeichert, nie unter einem Hash ihres
  Inhalts.** So kann niemand prüfen, ob du eine bestimmte, bekannte Datei speicherst.
  {source: docs/proposals/file-content-addressing.md | Inhaltsadressierte Dateien §3.1}

## Kryptografie {#cryptography}

Tenshu nutzt einen kleinen Satz gut untersuchter Bausteine, auf jeder Plattform dieselben.

| Baustein | Wofür Tenshu ihn nutzt |
|---|---|
| XChaCha20-Poly1305 | Verschlüsseln deiner Daten und der mit ihnen gespeicherten Schlüssel |
| X25519 | Aushandeln eines gemeinsamen Schlüssels, wenn ein Gerät hinzukommt, und Versiegeln von Daten für einen Empfänger |
| Ed25519 | Signieren jeder Änderung, die ein Gerät synchronisiert |
| HKDF-SHA-256 | Ableiten eines eigenen Schlüssels für jeden Zweck, jeweils mit eigener Kennzeichnung |
| Argon2id | Ableiten von Schlüsseln aus deiner Wiederherstellungsphrase und deiner Entsperr-Passphrase |
| SHA-256 | Kennungen und Integritätsprüfungen |
| AES-256-GCM | Nur dort, wo der Schlüsselspeicher eines Geräts es verlangt |

- **Auf diesen Bausteinen beruht das Bedrohungsmodell,** und es sagt das auch: Seine Garantien
  setzen voraus, dass keiner davon gebrochen wird, solange deine Daten gespeichert sind.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §4, Vertrauensannahme TA3}
- **XChaCha20-Poly1305 verschlüsselt und authentifiziert in einem Schritt.** Eine Änderung an
  verschlüsselten Daten wird erkannt und abgewiesen, nicht als Daten gelesen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A5 und TA3}
- **Argon2id macht jeden Rateversuch teuer.** Es kostet absichtlich Arbeitsspeicher und Zeit, sodass das
  Durchprobieren von Passphrasen langsam ist.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §8.6, Wiederherstellung}

## Quantencomputer {#quantum}

Ein ausreichend großer Quantencomputer würde X25519 und Ed25519 brechen. Heute gibt es keinen.
Das Risiko, das es heute schon gibt: Jemand speichert verschlüsselte Daten jetzt und öffnet sie,
sobald es einen gibt.

- **Deine gespeicherten Daten sind nicht die Schwachstelle.** Sie sind mit symmetrischen
  256-Bit-Schlüsseln verschlüsselt, die ein Quantencomputer schwächt, aber nicht bricht.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-Quanten-Schlüsselaustausch §1 und §2}
- **Die Übergabe von Schlüsseln schon.** Wenn ein Gerät hinzukommt oder du einen Ordner teilst,
  werden Schlüssel mit X25519 versiegelt und gehen über unseren Server. Wer eine Kopie speichert,
  könnte sie mit einem künftigen Quantencomputer öffnen, und die Schlüssel eines neuen Geräts
  öffnen dein ganzes Realm. Deshalb gehen wir das Koppeln zuerst an.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, T-PQ-01}
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-Quanten-Schlüsselaustausch §2 und §5}
- **Für Teilen und Mail veröffentlichte Schlüssel sind genauso betroffen.** Ein Quantencomputer
  kann ihre private Hälfte aus der öffentlichen berechnen und öffnen, was für sie versiegelt wurde.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, T-PQ-01}
- **Signaturen können warten.** Um eine zu fälschen, braucht man den Quantencomputer im Moment der Fälschung; heute gibt es also nichts, was sich aufzeichnen ließe.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-Quanten-Schlüsselaustausch §6}
- **Was wir planen:** Schlüssel mit X25519 und ML-KEM-768, dem Post-Quanten-Standard, gemeinsam zu versiegeln, damit sie sicher bleiben, solange eines von beiden hält. Das Koppeln
  kommt zuerst. Ein Datum gibt es noch nicht, und was jemand bereits kopiert hat, bleibt
  angreifbar.
  {source: docs/proposals/sync-post-quantum-key-exchange.md | Post-Quanten-Schlüsselaustausch §3, §5 und §7}

## Schlüssel auf deinen Geräten {#keys-on-devices}

- **Schlüssel liegen im Schlüsselspeicher des jeweiligen Systems:** im Schlüsselbund auf iPhone,
  iPad und Mac, im Android Keystore, in Windows DPAPI und im Secret Service unter Linux.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §4, Vertrauensannahme TA2}
- **Sie landen nie im Cloud-Backup deines Telefons.** Ein neues Telefon, das aus einem Backup
  wiederhergestellt wird, erbt deine Schlüssel nicht; du koppelst es oder gibst deine
  Wiederherstellungsphrase ein.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Widerruf der Zulassung §5b.7}
- **Im Browser sind die Schlüssel mit einem Passkey geschützt** und bleiben in diesem einen
  Browserprofil. Ein anderer Browser kommt durch Koppeln als eigenes Gerät in dein Realm.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, Browser-Synchronisierung}
- **Kein Passwort verschafft einem neuen Gerät deine Schlüssel.** Ein Browser bekommt sie wie
  jedes Gerät durch Koppeln von einem deiner Geräte oder aus deiner Wiederherstellungsphrase aus
  24 Wörtern.
  {source: docs/web/architecture.md | Web-Architektur §4.2 und §4.4}
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung}
- **Unter Linux hat der Schlüsselspeicher keine Sperre pro App.** Jedes Programm in deiner
  Sitzung kann einen entsperrten Schlüsselbund nach dem Schlüssel von Tenshu fragen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Nachtrag zur Schlüsselablage unter Linux}

## Ein Gerät entfernen {#removing-a-device}

- **Ein entferntes Gerät wird auf unserem Server gesperrt.** Sein nächster
  Synchronisierungsversuch wird abgewiesen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §9, Invariante I4}
- **Es behält, was es schon hatte.** Tenshu verschlüsselt dein Realm nicht neu, wenn du ein Gerät
  entfernst, und ein entferntes Gerät hat weiterhin die Schlüssel, die es bekommen hat. An neue Daten kommt es nur deshalb nicht, weil unser Server es nicht mehr bedient.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §8.5, T-K-01}
- **Ein Gerät mit deiner Wiederherstellungsphrase lässt sich nicht aussperren.** Die Phrase
  erzeugt jeden Schlüssel neu, also kann ein Gerät, das sie hat, jederzeit wieder beitreten. Gib
  sie nur auf Geräten ein, die du behältst.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Widerruf der Zulassung §5b.9}
- **Mit anderen geteilte Ordner funktionieren anders.** Wird ein Mitglied entfernt, ändert sich
  der Schlüssel des geteilten Ordners, sodass es spätere Änderungen nicht lesen kann.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §8.5, T-K-01}
  {source: docs/proposals/shared-realm-membership-grant.md | Mitgliedschaft in geteilten Realms}

## Wiederherstellung {#recovery}

- **Deine Wiederherstellungsphrase besteht aus 24 Wörtern, 256 Bit Zufall.** Deine Schlüssel
  werden aus ihr abgeleitet; gibst du sie auf einem neuen Gerät ein, ist dein Realm zurück.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A9}
- **Niemand sonst kann dein Realm wiederherstellen.** Verlierst du alle Geräte und die Phrase,
  sind deine Daten weg, und wir können sie nicht zurückholen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Invariante I7}
- **Sichere sie früh.** Bei einer neuen Einrichtung siehst du die Phrase erst später, in den Einstellungen.
  Bis du sie sicherst oder ein zweites Gerät hinzufügst, verlierst du mit diesem einen Gerät, was
  darauf ist.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, T-OB-01}

## Wovor Tenshu nicht schützt {#limits}

- **Ein Gerät, das bereits kompromittiert ist.** Schadsoftware oder jemand mit Root-Zugriff auf dein Gerät sieht, was du siehst.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, nicht abgedeckt}
- **Verkehrsanalyse.** Wie oben: Wann deine Geräte synchronisieren und mit wem, ist sichtbar.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, nicht abgedeckt}
- **Erzwungenes Entsperren.** Es gibt keine Notfall-Passphrase.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, nicht abgedeckt}
- **Dienstverweigerung durch unseren Server.** Er kann deine Daten weder lesen noch fälschen, aber er
  kann aufhören, sie auszuliefern.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §10, nicht abgedeckt}
- **Eine manipulierte App.** Tenshu verlässt sich darauf, dass du über App-Stores und signierte Installationsprogramme die echte App bekommst. Lädst du die Android-App direkt herunter, prüfe
  bei der ersten Installation den veröffentlichten Zertifikat-Fingerabdruck.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §4, Vertrauensannahme TA4}

## Weiterlesen {#read-more}

- [So funktioniert das Koppeln](/how-it-works/pairing/de), Schritt für Schritt.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung}
- [Tenshu im Vergleich](/how-it-works/compare/de) mit anderen verschlüsselten Cloud-Diensten.
  {source: docs/proposals/store-presence-and-support-pages.md | Store-Auftritt §4.10, die Vergleichsseite}
- Das vollständige Bedrohungsmodell: jedes Asset, jeder Angreifer und jedes akzeptierte Risiko.
  {source: docs/sync/threat-model.md | Bedrohungsmodell}
