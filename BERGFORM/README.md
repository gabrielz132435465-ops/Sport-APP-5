# BERGFORM 2.1.1 – Android-Radtrainings-App

BERGFORM verwaltet Radfahrten lokal, wertet freigegebene Trainingsdaten aus und erstellt einen Trainingsplan aus einem selbst gewählten Ziel. Der Trainingsplan entsteht ausschließlich aus deinem persönlichen Ziel; eine Zieldauer musst du nicht selbst festlegen.

## Persönliches Trainingsziel

Du legst ein Berg-, Distanz- oder Ausdauerziel fest und wählst das gewünschte Entwicklungstempo: **Langsam**, **Mittelschnell** oder **Schnell**. Die App schätzt daraus eine ungefähre Dauer als Wochenbereich und erstellt einen dazu passenden Plan mit zwei bis fünf selbst gewählten Trainingstagen pro Woche. Die Prognose wird neu berechnet, wenn weitere freigegebene Fahrten vorliegen.

Die Prognose ist bewusst eine Orientierung, keine Zusage. Ohne geeignete Referenzfahrten ist sie entsprechend ungenauer. Für die Ausgangsbasis berücksichtigt der Plan nur Fahrten ohne Motorunterstützung, die ausdrücklich für die Trainingsanalyse freigegeben wurden. Bei Wattdaten kann die App passende Wattbereiche aus der FTP ableiten; ohne belastbare FTP werden keine Wattwerte erfunden.

## Karten und Routen

- Die Karte ist direkt mit **MapLibre** eingebunden und verwendet den Online-Kartenstil von OpenFreeMap mit OpenStreetMap-Daten.
- Es wird **kein Deutschlandpaket** und kein Offline-Kartenbereich heruntergeladen. Kartenausschnitte werden bei Bedarf über das Internet geladen; der Karten-SDK verwaltet seinen normalen lokalen Cache.
- Neue Routen und Rundtouren werden über BRouter online berechnet. Eine Internetverbindung ist dafür erforderlich.
- Der Start kann über GPS übernommen oder durch Tippen auf die Karte festgelegt werden. Weitere Wegpunkte lassen sich auf der Karte hinzufügen und sortieren.
- Bei aktiven Trainingszielen werden verfügbare Routenvarianten passend zum Ziel verglichen. Die tatsächliche Länge und das Höhenprofil hängen vom Wegenetz und den verfügbaren Kartendaten ab.
- Gespeicherte Routen können lokal behalten und als GPX exportiert werden. Ohne Internet gibt es keine garantierte Kartenanzeige oder neue Routenberechnung.

Karten- und Routingdienste sind externe Dienste. Ihre Verfügbarkeit und Nutzungsbedingungen können sich ändern. Kartendaten © OpenStreetMap-Mitwirkende; Kartenstil und Kacheln von OpenFreeMap.

## Training und Auswertung

- Die Trainingsanalyse nutzt Dauer und – soweit vorhanden – Leistung, FTP und subjektive Anstrengung (RPE).
- Eine FTP-Schätzung erfolgt nur aus einer geeigneten, zusammenhängenden 20-Minuten-Leistungskurve. Eine manuell hinterlegte FTP hat Vorrang.
- Herzfrequenz wird vorsichtig mit vergleichbaren Fahrten verglichen. Es werden keine pauschalen persönlichen Pulszonen erfunden.
- Jede vierte Trainingswoche ist als leichtere Woche geplant. Umfang und Trainingsvorgaben orientieren sich an der gewählten Zielgeschwindigkeit und den verfügbaren Daten.
- Die Prognose und der Plan sind Trainingshilfen, keine medizinische Diagnostik und keine Garantie, ein bestimmtes Ziel bis zu einem bestimmten Datum zu erreichen.

## Ausstattung

- Das Bike-Profil speichert die hinterlegte Fahrradkonfiguration und die manuelle Akku-Einstellung. Es liest keine Motorwerte aus und verbindet sich nicht mit Bosch.
- Das Sportsline E15.9 Ergometer ist **nicht mit der App verbunden**. BERGFORM zeigt Trainingsvorgaben; Watt und Trittfrequenz werden am Ergometer selbst eingestellt. Es werden keine Ergometer-Istwerte übertragen oder aufgezeichnet.

## Fahrten verwalten

- FIT-Import mit GPS, Zeitreihe, Geschwindigkeit, Leistung, Trittfrequenz, Puls und Höhenwerten, sofern diese in der Datei vorhanden sind.
- GPX-Import mit GPS-Strecke und daraus geschätzter Distanz und Höhenmetern.
- Health-Connect-Import für verfügbare Radtouren.
- Manuelle Fahrteinträge sowie Fahrtendetails, Klassifizierung, Analysefreigabe und Löschen.
- Doppelte Importe werden erkannt und soweit möglich zusammengeführt.
- Motorunterstützte Fahrten bleiben in der Liste, zählen aber nicht zur Trainingsanalyse.
- GPS-Aufzeichnung über einen Android-Vordergrunddienst mit lokaler Zwischenspeicherung und Wiederherstellungsmöglichkeit.

Alle Fahrten und Trainingsdaten bleiben lokal auf dem Gerät. Die App hat kein Benutzerkonto und keinen eigenen Synchronisationsserver. Für die ausdrücklich angeforderte Routenberechnung werden Start- und Wegpunktkoordinaten an BRouter übertragen.

## Projekt bauen

### GitHub Actions

1. ZIP entpacken.
2. Den vollständigen Inhalt des Ordners `BERGFORM` in den Stamm eines GitHub-Repositorys kopieren – einschließlich `.github`.
3. Die Dateien in `main` oder `master` hochladen.
4. **Actions → BERGFORM Android APK** öffnen.
5. Nach erfolgreichem Lauf das Artefakt **BERGFORM-debug-apk** herunterladen und entpacken.
6. `app-debug.apk` auf das Android-Gerät übertragen und installieren.

Der Workflow führt Unit-Tests, Android Lint und `assembleDebug` aus. Bei einem Fehler zeigt der Actions-Lauf die konkrete Build-Meldung.

### Lokal mit Android Studio

- Java 17
- Android SDK Platform 36 und Build Tools 36.0.0
- Gradle 8.11.1
- Android Gradle Plugin 8.9.1
- Kotlin 2.1.21

Verwendete Kernbibliotheken: Jetpack Compose, Material 3, Gson, Garmin FIT SDK, Health Connect und MapLibre Android SDK.

## Bekannte Grenzen

- Kartenanzeige, Kartendaten und neue BRouter-Routen benötigen Internet. Es gibt keinen vollständigen Offline-Kartenmodus.
- Die Dauerprognose ist eine grobe Schätzung aus Ziel und freigegebenen Referenzfahrten. Bei wenigen oder fehlenden Daten ist die Unsicherheit höher.
- GPS allein misst keine Leistung, Trittfrequenz oder Herzfrequenz. Diese Werte werden nicht aus GPS abgeleitet.
- Die Genauigkeit importierter GPS-Distanzen und Höhenmeter hängt von der jeweiligen Datei und den darin enthaltenen Messpunkten ab.
- Routingpräferenzen beruhen auf OpenStreetMap-Wegattributen; einzelne ungeeignete oder unbefestigte Abschnitte können nicht immer ausgeschlossen werden.
- Die Trainingsanalyse ist eine regelbasierte Näherung und ersetzt weder eine medizinische Diagnostik noch eine individuelle Trainerbetreuung.

## Version 2.1.1

- Alte feste Trainingsplan-Engine und Fristeneingabe entfernt; nur persönliche Ziele erzeugen einen Plan.
- Individueller Zielplan mit Langsam-/Mittelschnell-/Schnell-Auswahl und grober Dauerprognose.
- Trainingsumfang wird über die geschätzte Plandauer schrittweise aufgebaut und in regelmäßigen Abständen reduziert.
- MapLibre-Karte auf Online-Kartenbetrieb ohne Deutschland- oder Regionsdownload umgestellt.
- Offline-Kartenmanager und nicht mehr benötigte Offline-Download-Komponenten entfernt.
- MapView-Erzeugung, Lifecycle und Neuinitialisierung abgesichert; Kartenfehler werden angezeigt.
- Kartenroute aus der Zielplanung direkt erreichbar; Rundtouren und Streckenberechnung bleiben verfügbar.
- App-Version: `2.1.1` / `versionCode 27`.

## Prüfumfang

Der Quelltext und die Projektstruktur wurden statisch geprüft. In der Erstellungsumgebung ist kein Gradle-Build verfügbar und der Download externer Build-Abhängigkeiten ist nicht erreichbar. Daher wurden hier weder ein APK-Build noch ein Laufzeittest auf einem Android-Gerät ausgeführt. Der verbindliche Build- und Testlauf erfolgt über den beigefügten GitHub-Actions-Workflow.
