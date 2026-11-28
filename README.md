# AreaDigger (Fabric 1.21.11)

Mod kliencki, ktory kopie prostopadloscian np. 25x25x5. Dziala w fazach:
  Faza 0 - WEJSCIE: kopie komorke w lewym rogu, wchodzi do niej, plynnie skreca glowe w prawo i kopie pasek 1x2 wzdluz przedniej krawedzi.
  Faza 1 - DOLNE WARSTWY (poziom nog i glowy), na kazdym "stanowisku":
           wycentrowanie na srodku bloku w prawym rogu + patrzenie idealnie przed siebie -> przejscie w LEWO (kopie blok pod celownikiem)
           -> na lewym koncu obrot na kat (yaw +0.1 / pitch 24.7) -> przejscie w PRAWO
           -> marsz 4 bloki do przodu (na 4. bloku znowu centrowanie + patrzenie prosto) -> to samo od nowa.
           Stanowiska to rzedy 0, 4, 8, ... a ostatnie jest ograniczone do konca obszaru (np. dla 13x13x5: 0, 4, 8 = wykopane 4, 8, 13 rzedow).
           Gdy po parze przejsc w zasiegu nadal sa bloki, para jest powtarzana (max 2 razy), potem mod i tak idzie dalej.
  Faza 2 - DALEKI ROG: gdy w CALYM obszarze na poziomie nog i glowy nie ma juz blokow (sprawdzane po kazdym przejsciu),
           mod idzie do dalekiego prawego rogu, centruje sie na srodku bloku i plynnie patrzy idealnie w gore.
  Faza 3 - GORNE WARSTWY: glowa zablokowana prosto w gore, postac chodzi wezykiem po calym obszarze i kopie tylko bloki nad soba.
  Faza 4 - SPRZATANIE: jesli gdzies zostal blok (np. spadl zwir), mod idzie i go kopie.
  Faza 5 - POWROT: postac wraca w miejsce, z ktorego zaczela.
  Faza 6 - CZEKANIE (petla): czeka az obszar sie odnowi i zaczyna od fazy 0.
Dla wysokosci <= 2 nie ma gornych warstw - po fazie 1 od razu sprzatanie i powrot.
Stale do ustawienia w Digger.java: ADVANCE_BLOCKS (4) - o ile rzedow przesuwa sie stanowisko, MAX_REPEATS (2) - ile razy powtorzyc pare przejsc.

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
Praca w tle: mod dziala tez, gdy okno Minecrafta jest w tle (przelaczone na inne okno). W grze wylacz pauze po utracie fokusu: F3+P (inaczej w grze jednoosobowej swiat sie zatrzyma).
Stan JEDEN BLOK PRZED lewym rogiem obszaru, twarza w kierunku kopania (podloga pod toba i pod obszarem ma istniec). Dalej mod robi wszystko sam (fazy 0-6 powyzej):
  /dig start 25 25 5     dlugosc (przed siebie) x szerokosc (w prawo) x wysokosc (w gore, max 6)
  /dig start             to samo co 25 25 5
  /dig stop              stop
  (po skonczeniu kopania postac sama wraca w miejsce, z ktorego zaczela)
  /dig status            postep
  /dig config            aktualne ustawienia

Ustawienia (zapisuja sie same w config/areadigger.json):
  /dig eat true|false          Auto Eat (jedzenie z hotbara)
  /dig eatlevel 14             jedz gdy glod <= 14 (0-20)
  /dig repair true|false       Auto Repair
  /dig repaircmd /repair       komenda naprawy (nie czesciej niz co 10 s)
  /dig repairdelay 15          co ile minut wysylac komende naprawy
  /dig repairpct 20            prog wytrzymalosci w % (dla Auto Replace)
  /dig loop true|false         petla (domyslnie WLACZONA): po skonczeniu wraca, czeka az obszar sie odnowi i kopie od nowa
  /dig looppct 100             nowy cykl startuje gdy tyle % obszaru znow jest wypelnione (domyslnie 100)
  /dig replace true|false      Auto Replace (zamiana kilofa na lepszy z hotbara)
  /dig timer 1 5 /sell all     timer 1: komenda co 5 minut
  /dig timer 1 off             wylacz timer (sa 3 timery)
