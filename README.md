# AreaDigger (Fabric 1.21.11)

Mod kliencki, ktory kopie prostopadloscian np. 25x25x5:
1. Faza 1 - dwie dolne warstwy naraz: idziesz w prawo i kopiesz 2x2 przed soba (glowa obraca sie plynnie), potem 2 kratki do przodu i z powrotem (wezykiem).
2. Faza 2 - pozostale warstwy: patrzy prosto w gore i kopie kolumne nad soba, wracajac wezykiem.

## Budowanie JAR-a
### Sposob A - lokalnie (Windows)
1. Zainstaluj JDK 21 lub nowszy (np. Temurin: adoptium.net).
2. Otworz CMD w tym folderze i wpisz:  gradlew.bat build
3. Gotowy plik: build\libs\areadigger-1.0.0.jar  (NIE ten z "-sources")

### Sposob B - bez instalowania czegokolwiek (GitHub Actions)
1. Zaloz darmowe konto na github.com i nowe repozytorium.
2. Wgraj do niego CALA zawartosc tego folderu (razem z ukrytym folderem .github).
3. Zakladka Actions -> workflow "build" -> po zakonczeniu pobierz "Artifacts" -> w srodku areadigger-1.0.0.jar

## Instalacja
Minecraft 1.21.11 + Fabric Loader + Fabric API (1.21.11). JAR wrzuc do .minecraft/mods

## Uzycie
Stan W LEWYM ROGU obszaru (na komorce startowej), twarza w kierunku kopania (podloga pod toba i pod obszarem ma istniec):
  /dig start 25 25 5     dlugosc (przed siebie) x szerokosc (w prawo) x wysokosc (w gore, max 6)
  /dig start             to samo co 25 25 5
  /dig stop              stop
  /dig status            postep
  /dig config            aktualne ustawienia

Ustawienia (zapisuja sie same w config/areadigger.json):
  /dig eat true|false          Auto Eat (jedzenie z hotbara)
  /dig eatlevel 14             jedz gdy glod <= 14 (0-20)
  /dig repair true|false       Auto Repair
  /dig repaircmd /repair       komenda naprawy (nie czesciej niz co 10 s)
  /dig repairdelay 15          co ile minut wysylac komende naprawy
  /dig repairpct 20            prog wytrzymalosci w % (dla Auto Replace)
  /dig replace true|false      Auto Replace (zamiana kilofa na lepszy z hotbara)
  /dig timer 1 5 /sell all     timer 1: komenda co 5 minut
  /dig timer 1 off             wylacz timer (sa 3 timery)
