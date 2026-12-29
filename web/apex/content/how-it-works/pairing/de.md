---
# So funktioniert das Koppeln, German: a translation of en.md (support-pages/howItWorks.ts).
# ⚠ Machine-translated, pending native review: flip `reviewed` once a native speaker has read it.
# Same sections, sources and links as en.md. Name no competitor (D6), no em dash.
lang: de
reviewed: false
title: So funktioniert das Koppeln: ein Gerät zu Tenshu hinzufügen
description: Wie ein neues Gerät deinem Tenshu-Realm beitritt: der QR-Code, der sechsstellige Code, den du vergleichst, was unser Server beim Koppeln sieht und was das neue Gerät bekommt.
heading: So funktioniert das Koppeln
---

Ein Gerät zu Tenshu hinzuzufügen heißt *Koppeln*. Deine Schlüssel wandern von einem Gerät, das du schon nutzt, über unseren Server zum neuen, ohne dass der Server sie je lesen kann. Diese Seite erklärt, wie. Das Gesamtbild steht unter [So funktioniert Tenshu](/how-it-works/de).

## Kurz gesagt {#in-short}

- **Ein Gerät zeigt einen QR-Code, das andere scannt ihn.** Der QR-Code enthält einen öffentlichen Einmalschlüssel und ein Einmalgeheimnis: 128 zufällige Bits aus dem sicheren Zufallszahlengenerator deines Geräts. Das Geheimnis erreicht unseren Server nie.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 1}
- **Beide Geräte zeigen denselben sechsstelligen Code, und du vergleichst die beiden.** Das schützt vor Man-in-the-Middle-Angriffen: Stimmen sie überein, hat sich niemand dazwischengeschaltet, auch nicht unser Server. Dann bestätigst du das neue Gerät auf dem, das du
  schon nutzt.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 3}
  {source: docs/sync/threat-model.md | Bedrohungsmodell §4, Vertrauensannahme TA5}
- **Deine Schlüssel werden verschlüsselt übertragen, lesbar nur für das neue Gerät.** Unser Server leitet Daten
  weiter, die er nicht lesen kann, und vergisst sie innerhalb von Minuten.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §5, zentrale Sicherheitsmerkmale}

## Schritt für Schritt {#step-by-step}

1. **Dein vorhandenes Gerät erzeugt ein Einmal-Schlüsselpaar und ein Geheimnis.** Es zeigt
   beides als QR-Code. Die private Hälfte existiert nur im Arbeitsspeicher und nur, solange der
   Kopplungsbildschirm offen ist.
   {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §2 und §3, Schritt 1}
2. **Das neue Gerät scannt den Code und erzeugt ein eigenes Einmal-Schlüsselpaar.** Es schickt
   unserem Server seine öffentlichen Schlüssel, seinen Namen, verschlüsselt mit einem aus dem
   Geheimnis abgeleiteten Schlüssel, und einen Hash des Geheimnisses, nie das Geheimnis selbst.
   {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 2}
3. **Beide Geräte berechnen mit X25519 einen gemeinsamen Schlüssel.** Daraus leitet jedes den
   sechsstelligen Code ab. In den Code fließen auch Signaturschlüssel, Kennung und Name des neuen Geräts ein, sodass eine Änderung an einem davon den Code ändert.
   {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 3, SAS v2}
4. **Du vergleichst die Codes und bestätigst.** Dein vorhandenes Gerät zeigt den Namen des neuen
   Geräts und den Code und bestätigt genau das Gerät, für das dieser Code berechnet wurde, auch
   wenn später eine andere Anfrage eintrifft.
   {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 3}
   {source: docs/sync/threat-model.md | Bedrohungsmodell §8.1, T-P-14}
5. **Dein vorhandenes Gerät verschlüsselt die Realm-Schlüssel mit dem gemeinsamen Schlüssel und
   schickt sie.** Das neue Gerät entschlüsselt sie, signiert seinen eigenen Eintrag in deiner
   Geräteliste und beginnt zu synchronisieren.
   {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritte 3 bis 5}

## Wovor der sechsstellige Code schützt {#the-code}

- **Ein Server, der eigene Schlüssel unterschiebt.** Um deine Schlüssel zu lesen, müsste jemand, der dazwischensitzt, den öffentlichen Schlüssel des neuen Geräts durch seinen eigenen ersetzen. Deine
  beiden Geräte würden dann unterschiedliche Codes berechnen, und du würdest den Unterschied vor dem Bestätigen sehen.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 3, SAS v2}
- **Ein Server, der das Gerät umbenennt.** Der Name, den du bestätigst, ist Teil des Codes; ein
  geänderter Name ändert also den Code.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 3, SAS v2}
- **Jemand, der den QR-Code früher fotografiert hat.** Schließt du den Kopplungsbildschirm, werden
  seine Schlüssel verworfen; ein alter QR-Code kann keine Kopplung abschließen.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §5, Sitzungsisolation}
- **Er setzt voraus, dass du hinsiehst.** Der Code hilft nur, wenn du prüfst, dass beide
  Bildschirme dieselben Ziffern zeigen.
  {source: docs/sync/threat-model.md | Bedrohungsmodell §4, Vertrauensannahme TA5}

## Was unser Server sieht {#what-we-see}

- **Einen Hash des Geheimnisses,** um die beiden Geräte zusammenzuführen, nie das Geheimnis.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A6, Nachtrag zu Kopplungs-Metadaten}
- **Kennung und öffentliche Schlüssel des neuen Geräts,** die er ohnehin speichert, sobald das Gerät hinzugefügt ist.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A6, Nachtrag zu Kopplungs-Metadaten}
- **Den Gerätenamen nur verschlüsselt,** aufgefüllt, damit seine Länge wenig verrät.
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A6, Nachtrag zu Kopplungs-Metadaten}
- **Wann gekoppelt wird und von welchen IP-Adressen aus.**
  {source: docs/sync/threat-model.md | Bedrohungsmodell, Asset A6, Nachtrag zu Kopplungs-Metadaten}
- **Nichts davon lange.** Eine Kopplungsanfrage und ihre Antwort behält er 7 Minuten. Ein neues Gerät,
  das 5 Minuten lang nichts hört, gibt auf, und du beginnst von vorn.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §3, Schritt 2, und §6, Zeitlimits}

## Was das neue Gerät bekommt {#what-it-receives}

- **Die Schlüssel, um in deinem Realm zu lesen und zu schreiben.** Damit liest es, was in deinem Realm
  ist, und synchronisiert wie deine anderen Geräte.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Widerruf der Zulassung §5b.1}
- **Nicht deine Wiederherstellungsphrase.** Ein gekoppeltes Gerät bekommt nie den Hauptschlüssel
  deines Realms. Nur wenn die Phrase eingegeben wird, kann ein Gerät jeden Schlüssel neu erzeugen.
  {source: docs/proposals/admission-revocation-names-the-capability.md | Widerruf der Zulassung §5b.1 und §5b.4}
- **Es kann später entfernt werden.** Beim Entfernen wird es auf unserem Server gesperrt; was es schon
  synchronisiert hat, behält es. [Ein Gerät entfernen](/how-it-works/de#removing-a-device).
  {source: docs/sync/threat-model.md | Bedrohungsmodell §8.5, T-K-01}

## Einen Browser hinzufügen {#adding-a-browser}

- **Der Browser zeigt den QR-Code, und dein Telefon scannt ihn.** Ein ganz neuer Browser weiß noch
  nichts über dein Realm und kann deshalb nicht die Art Code erzeugen, die ein Telefon zeigt. Die Richtung ist umgekehrt, die Kryptografie dieselbe. 
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §2 und §4, Angebotsablauf}
- **Hier zeigt der Browser seinen Code erst nach deiner Bestätigung.** Das Scannen des Browser-QR-Codes
  bindet dein Telefon an den Schlüssel dieses Browsers; der Code bestätigt danach, dass die
  Schlüssel dort angekommen sind, wo du sie haben wolltest.
  {source: docs/sync/pairing-flow.md | Ablauf der Gerätekopplung §4.5, Zeitpunkt des Codes}
