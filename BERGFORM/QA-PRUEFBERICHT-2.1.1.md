# BERGFORM 2.1.1 – Änderungs- und Prüfbericht

## Umgesetzt

- Den fest eingebauten 8-Wochen-Trainingsplan, die alte Kalender-/Anpassungslogik und die Eingabe einer Zieldauer entfernt.
- Persönliche Trainingsziele (Berg, Distanz, Ausdauer) mit den Tempi **Langsam**, **Mittelschnell** und **Schnell** ergänzt.
- Eine grobe, datenabhängige Dauerprognose als Wochenbereich ergänzt. Die Anzeige weist auf geringe Referenzdaten hin; es wird kein fixes Erreichungsdatum zugesagt.
- Trainingsplan wird dynamisch aus Ziel, Trainingshäufigkeit, ausgewählten Wochentagen, jüngeren freigegebenen Fahrten und – sofern vorhanden – FTP erzeugt.
- Bei einer geänderten Trainingsvorgabe werden erledigte Einheiten nicht fälschlich weiter übernommen.
- Zielrelevante Daten werden getrennt bewertet: Höhenmeter für Bergziele, Distanz für Distanzziele, Fahrzeit und/oder Distanz für Ausdauerziele.
- Alte feste Bergvorgabe von der Startseite entfernt.
- MapLibre-Karte auf Online-Kartenbetrieb umgestellt; kein Download von Deutschland oder Regionen.
- Veralteten Offline-Kartenmanager entfernt. MapView-Initialisierung, Lifecycle, Neuaufbau und Fehleranzeige überarbeitet.
- Kartenaufruf aus der persönlichen Zielplanung ergänzt; Strecken und Rundtouren werden über BRouter berechnet und lokal gespeichert.
- Überflüssige Erläuterungstexte in zentralen Ansichten gekürzt.
- Ergometer bleibt manuell: keine Verbindung und keine Übertragung von Istwerten.
- Bike-Akku-Einstellung bleibt manuell; motorunterstützte Fahrten werden weiterhin aus der Trainingsbasis ausgeschlossen.

## Lokale Prüfungen

- 32 gezielte Kotlin-Unit-Tests für Zielplanung und Trainingsanalyse bestanden.
- AndroidManifest.xml erfolgreich als XML geparst.
- Projekt nach alten festen Plan-Klassen, 8-Wochen-Vorgaben und Offline-Kartenmanager-Referenzen durchsucht; keine aktiven Referenzen gefunden.
- Versionsangaben auf 2.1.1 / versionCode 27 vereinheitlicht.

## Nicht in dieser Umgebung ausführbar

- Kein vollständiger Android-Gradle-Build, Android Lint oder vollständiger Gradle-Testlauf: Gradle/Android-SDK und die benötigten externen Build-Abhängigkeiten stehen in dieser Umgebung nicht vollständig zur Verfügung.
- Kein Installations- oder Laufzeittest auf einem Android-Gerät. Insbesondere muss die Kartenansicht nach dem GitHub-Actions-Build auf dem Gerät geprüft werden. Bei weiterem Absturz werden Logcat-Fehlerdetails benötigt.

Der beigefügte GitHub-Actions-Workflow führt `testDebugUnitTest`, `lintDebug` und `assembleDebug` aus und lädt bei Erfolg die Debug-APK hoch.
