# P3 Overlay

Android-app voor de Thermal Master **P3** (en P1) die het thermische beeld als overlay over de
telefooncamera legt. Geen account, geen cloud, en **geen INTERNET-permissie**: de app kán niets
versturen.

Het USB-protocol komt uit [QtThermal](https://github.com/WereCatf/QtThermal) (Apache-2.0) en is
naar Kotlin overgezet. Het gebruikt de gewone USB-host-API van Android, dus root en libusb zijn
niet nodig.

## Functies
- Thermisch beeld over de achter- of voorcamera, met instelbare dekking.
- Modi: **Overlay**, **Alleen warm** en **Alleen koud** (met drempel), en **Alleen thermisch**.
- Paletten: Ironbow, Inferno, Regenboog, Wit-heet en Zwart-heet.
- Metingen: temperatuur in het midden, markers bij min en max, en een meetpunt waar je tikt
  (lang drukken wist het meetpunt). Emissiviteit is instelbaar.
- Bereik automatisch (1e–99e percentiel, afgevlakt) of vastgezet. Gain hoog (−20…150 °C) of
  laag (0…550 °C). Met de NUC-knop kalibreer je de camera handmatig.
- **Uitlijnen**: sleep om te verschuiven, knijp om te schalen, dubbeltik voor een reset. Draaien
  en spiegelen gaan per kwartslag, voor elke manier van insteken.
- **Parallaxcorrectie**: de P3 zit een stuk onder de telefooncamera. Lijn één keer uit en zet
  daarna de afstandsschuif op de afstand tot je onderwerp; de app verschuift het beeld zelf. De
  lensafstand is instelbaar (2–20 cm).
- **Foto** slaat drie bestanden op:
  - een PNG van wat je ziet, in `Pictures/P3Overlay`;
  - een CSV met °C per pixel, in `Download/P3Overlay`;
  - een 16-bit PGM met de ruwe sensorwaarden in 1/64 K, ook in `Download/P3Overlay`.

## Installeren
1. Open op je telefoon
   https://github.com/mlstolk/ThermalMaster-P3-overlay/releases/download/latest/P3Overlay.apk
   (altijd de nieuwste build). Elke build staat ook onder **Actions → Build APK → Artifacts**,
   maar die zijn alleen te downloaden als je bent ingelogd.
2. Zet op je telefoon "installeren uit onbekende bronnen" aan voor je browser of bestandsbeheer,
   en open de APK.
3. Steek de P3 in de telefoon. Android vraagt of P3 Overlay mag openen; kies **altijd**.

## Eerste keer uitlijnen
1. Richt op iets warms op 3 m of meer, zoals een radiator of een persoon. Zet de afstandsschuif op
   die afstand.
2. Gebruik **Draai** en **Spiegel** tot het thermische beeld dezelfde kant op staat als het
   camerabeeld.
3. Tik op **Uitlijnen**. Sleep en knijp tot de randen samenvallen, en tik daarna op **Klaar**.
4. Kijk je daarna naar iets dichterbij, zet dan alleen de afstandsschuif op die afstand.

Op minder dan ongeveer 1 m wordt de correctie gevoelig voor kleine fouten in de afstand. Met een
korte USB-C-verlengkabel kun je de P3 vlak naast de camera zetten en de lensafstand op 2 cm
instellen.

## Zelf bouwen
```
./gradlew assembleRelease     # APK in app/build/outputs/apk/release/
./gradlew testDebugUnitTest   # protocoltests
```
JDK 17 is nodig. GitHub Actions bouwt bij elke push automatisch een APK (zie
`.github/workflows/build.yml`).

## Licentie
Apache-2.0. Het protocol is afgeleid van QtThermal © WereCatf (Apache-2.0).
