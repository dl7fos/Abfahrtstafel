# Abfahrtstafel

Android-App von merkst.de: Abfahrten in der Nähe, für blinde, sehbehinderte und sehende Menschen. Kostenlos, ohne Werbung, ohne Konto.

- Umgebung: die zehn nächsten Haltestellen, sortierbare Favoriten, Suche
- Starten mit: Haltestellen, Favoriten oder der Tafel der nächsten Haltestelle. Diese folgt dem Standort und wechselt erst beim Halten, die Regeln stehen in `Wache.kt`
- Favoriten in eigener Reihenfolge oder zuletzt genutzte oben
- Tafel: Uhrzeit, Gleis, Ziel, Verspätung, Ausfall, Störungsmeldungen; frischt sich jede Minute auf
- Ankünfte: vorübergehend umschaltbar, mit Herkunft, auch für endende Fahrten
- Filter für Linien und Gleise: einzelne aussortieren oder nur bestimmte zeigen, bei Favoriten gespeichert, mit eigener Taste zum Ausschalten
- Hell: Haltestellen blau, Abfahrten gelb, Ankünfte weiß
- Abfahrten gelb, Ankünfte weiß wie bei den Aushängen am Bahnhof
- Uhrzeit, bis 90 Minuten im Voraus mit Restzeit
- Runde Zurück-Schaltfläche, gedrückt halten führt zur Haltestellenauswahl
- Deutsch und Englisch, die Texte stehen in `Sprache.kt`
- Fahrt: alle Halte, jeder führt zu seiner eigenen Tafel
- Verkehrsmittel je Haltestelle oder für alle Haltestellen an- und abwählbar, überall zurücksetzbar
- Kopieren legt die ganze Liste in die Zwischenablage

Daten: [Transitous](https://transitous.org/sources/), dazu OpenStreetMap und Mitwirkende. Transitous verlangt quelloffene, nicht kommerzielle Nutzung, eine Kennung mit Kontakt und sparsame Abfragen (https://transitous.org/api/).

Bauen: Android SDK 36, `gradle :app:assembleRelease`. Tests: `gradle :app:testDebugUnitTest`, mit `BILDER=/ordner` entstehen Bildschirmfotos, mit `LIVE=1` läuft ein Test gegen den echten Dienst. Der Testschlüssel `app/test.keystore` liegt nicht im Archiv.

## Lizenz

Quelltext siehe [LICENSE](LICENSE). Das Logo von merkst.de gehört Stephan Merk. Schrift Source Sans 3 von Adobe, SIL Open Font License 1.1. Material Icons von Google, Apache-Lizenz 2.0.
