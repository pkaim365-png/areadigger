# AreaDigger (Fabric 1.21.11)

Mod kliencki, ktory kopie prostopadloscian np. 13x13x5. Dziala w fazach:
  Faza 0 - USTAWIENIE: postac centruje sie na srodku bloku, na ktorym stoi, plynnie ustawia kat patrzenia
           yaw = kierunek kopania (np. 90.0 przy patrzeniu na zachod) / pitch 33.0 i idzie w PRAWO do ostatniej kolumny
           obszaru, kopiac blok pod celownikiem.
  Faza 1 - PIERWSZY RZAD: 1 blok do przodu, centrowanie na srodku bloku, kat yaw = kierunek kopania / pitch 16.0,
           przejscie w LEWO do kolumny 0 z kopaniem pod celownikiem. Na koncu staje i dokopuje.
  Faza 2 - KOLEJNE RZEDY: w kolko: 2 bloki do przodu, centrowanie, ten sam kat (pitch 16.0), przejscie w druga strone
           (prawo, lewo, prawo...) z kopaniem. PO KAZDYM PRZEJSCIU sprawdza, czy w calym obszarze na poziomie nog i glowy
           nie ma juz blokow - jesli nie ma, od razu faza 3. Po dojsciu na ostatni rzad, jesli cos zostalo, powtarza
           przelot z powrotem (co 1 rzad), potem znowu do przodu itd. (max MAX_SWEEP_REPEATS = 6 powtorzen, potem
           mod i tak idzie dalej, a sprzatanie dokopie reszte).
  Faza 3 - DALEKI ROG: idzie do dalekiego prawego rogu, centruje sie na srodku bloku i plynnie patrzy idealnie w gore.
  Faza 4 - GORNE WARSTWY: glowa zablokowana prosto w gore, postac chodzi wezykiem po calym obszarze i kopie tylko bloki nad soba.
  Faza 5 - SPRZATANIE: jesli gdzies zostal blok (np. spadl zwir), mod idzie i go kopie.
  Faza 6 - POWROT: postac wraca w miejsce, z ktorego zaczela.
  Faza 7 - CZEKANIE (petla): czeka az obszar sie odnowi i zaczyna od fazy 0.
WIELE GENERATOROW (max 5): /dig start 13 13 5 otwiera okno. Przyciskiem wybierasz liczbe generatorow (1-5); dla 2-5 pojawiaja sie
  pola na wspolrzedne "X Y Z" bloku, przed lewym rogiem generatora, na ktorym stoisz zaczynajac kopanie (jak "Block:" w F3; Y musi sie zgadzac - mod wchodzi dokladnie na ten blok i dopiero wtedy centruje sie na jego srodku; generator 1 = tam, gdzie
  stoisz przy /dig start). Po sprzataniu generatora mod wraca na blok, na ktorym zaczal ten generator, i IDEALNIE centruje sie na jego srodku (ostatnie centymetry na shifcie, rusza dopiero gdy calkiem stanie) i stamtad idzie KARDYNALNIE (glowa tylko 0/90/180/270 stopni, plynny obrot; przed KAZDYM skretem najpierw rownie dokladne centrowanie na srodku biezacego bloku (shift, pelne zatrzymanie), potem obrot glowy; najpierw krotsza os, potem dluzsza) na wspolrzedne
  nastepnego (skacze na bloki do 1 wysokosci, a gdy trafi na sciane nie do przeskoczenia, skreca o 90 stopni w bok i obchodzi ja, potem wraca na kurs) i robi fazy 0-5 od nowa (te same wymiary i ten sam kierunek kopania). Jesli marsz do kolejnego generatora trwa ponad 90 s bez postepu (utknal), postac wraca na punkt startu 1. generatora zamiast wylaczac moda. Po ostatnim wraca na pozycje startowa
  pierwszego (faza 6), a w petli (faza 7) czeka na odnowienie generatora 1 i zaczyna caly proces od nowa. Wpisane wspolrzedne sa zapamietywane.
POMIJANIE WYKOPANYCH GENERATOROW: po skonczeniu generatora mod liczy, ile % nastepnego jest puste (powietrze). Jesli wiecej niz skippct (domyslnie 50),
  generator jest pomijany i mod idzie do kolejnego. Gdy wszystkie pozostale sa pominiete: skipmode home = wraca na start, skipmode least = idzie (raz na cykl)
  do tego, ktory ma najwiecej pelnych blokow. Z daleka procent jest liczony tylko, gdy chunki generatora sa zaladowane; inaczej sprawdza sie po dojsciu na miejsce.
  /dig gens pokazuje aktualny % kazdego generatora, /dig skippct 50, /dig skipmode home|least.
Dla wysokosci <= 2 nie ma gornych warstw - po fazie 2 od razu sprzatanie i powrot.
Stale w Digger.java: PH0_PITCH (33), SWEEP_PITCH (16), ROW_STEP (2), REPEAT_STEP (1), MAX_SWEEP_REPEATS (6),
AREA_AHEAD (1 = stoisz tuz PRZED obszarem; 0 = stoisz juz w pierwszym rzedzie).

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
Stan w LEWYM rogu obszaru (domyslnie jeden blok przed nim), twarza w kierunku kopania (podloga pod toba i pod obszarem ma istniec). Dalej mod robi wszystko sam (fazy 0-7 powyzej):
  /dig start 13 13 5     dlugosc (przed siebie) x szerokosc (w prawo) x wysokosc (w gore, max 6)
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
  /dig looppct 75              nowy cykl startuje gdy tyle % obszaru znow jest wypelnione (domyslnie 75)
  /dig replace true|false      Auto Replace (zamiana kilofa na lepszy z hotbara)
  /dig timer 1 5 /sell all     timer 1: komenda co 5 minut
  /dig timer 1 off             wylacz timer (sa 3 timery)
