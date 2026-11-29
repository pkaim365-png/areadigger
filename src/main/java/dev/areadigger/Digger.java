package dev.areadigger;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Kopie prostopadloscian: dlugosc (przed siebie) x szerokosc (w prawo) x wysokosc (w gore).
 *
 * Ustawienie: stan w LEWYM rogu obszaru, twarza w kierunku kopania. Domyslnie jeden blok PRZED obszarem
 * (AREA_AHEAD = 1); jesli stoisz juz w pierwszym rzedzie obszaru, ustaw AREA_AHEAD = 0.
 *
 * Fazy:
 *  0 USTAWIENIE     - centruje sie na srodku bloku, na ktorym stoi, ustawia kat (yaw = kierunek kopania, pitch 33)
 *                     i idzie w PRAWO do ostatniej kolumny obszaru, caly czas kopiac blok pod celownikiem.
 *  1 PIERWSZY RZAD  - 1 blok do przodu, centrowanie na srodku bloku, kat (yaw = kierunek kopania, pitch 16),
 *                     przejscie w LEWO do kolumny 0, kopiac pod celownikiem.
 *  2 KOLEJNE RZEDY  - w kolko: 2 bloki do przodu, centrowanie, ten sam kat (pitch 16), przejscie w druga strone
 *                     (prawo, lewo, prawo...) z kopaniem. Po kazdym przejsciu sprawdza, czy na poziomie nog i glowy
 *                     w calym obszarze nie ma juz blokow -> wtedy od razu faza 3. Po dojsciu na ostatni rzad, jesli
 *                     cos zostalo, powtarza przelot z powrotem (co 1 rzad), potem znowu do przodu itd.
 *                     (max MAX_SWEEP_REPEATS powtorzen).
 *  3 DALEKI ROG -> 4 GORNE WARSTWY -> 5 SPRZATANIE -> 6 POWROT -> 7 CZEKANIE (petla).
 *
 * Wiele generatorow (max 5): po sprzataniu generatora idzie na wspolrzedne nastepnego (powrot na blok startowy, potem marsz kardynalny: skok na bloki do 1 wysokosci, sciany obchodzone bokiem)
 * i powtarza fazy 0-5 (te same wymiary, ten sam kierunek). Po ostatnim wraca na pozycje startowa pierwszego.
 */
public class Digger {
    /** Faza 0: pitch (w dol = plus), yaw = kierunek kopania (jak w F3: 90.0 / 33.0 przy patrzeniu na zachod). */
    private static final float PH0_PITCH = 33.0f;
    /** Fazy 1-2: pitch (jak w F3: 90.0 / 16.0 przy patrzeniu na zachod). */
    private static final float SWEEP_PITCH = 16.0f;
    /** O ile rzedow obszar zaczyna sie przed Toba w chwili /dig start (1 = stoisz tuz przed obszarem). */
    private static final int AREA_AHEAD = 1;
    /** Ile rzedow do przodu w fazie 2 po kazdym przejsciu (pierwszy przelot). */
    private static final int ROW_STEP = 2;
    /** Ile rzedow miedzy przejsciami w powtorzeniach fazy 2 (dokladniejsze dokopywanie reszty). */
    private static final int REPEAT_STEP = 1;
    /** Ile razy max powtorzyc faze 2 (przelot tam/z powrotem), gdy na poziomie nog i glowy nadal sa bloki. Potem mod i tak idzie dalej. */
    private static final int MAX_SWEEP_REPEATS = 6;
    /** Max tickow (20 = 1 s) dokopywania bloku pod celownikiem na koncu przejscia, zanim mod ruszy dalej. */
    private static final int FINISH_TICKS = 60;

    private static final int PH_ENTRY = 0, PH_SWEEP = 1, PH_ROWS = 2, PH_CORNER = 3, PH_UPPER = 4,
        PH_CLEAN = 5, PH_HOME = 6, PH_WAIT = 7, PH_TRAVEL = 8;
    private static final int TRAVEL_NEXT_GEN = 0, TRAVEL_HOME = 1;
    private static final String[] PH_NAMES = {
        "ustawienie i marsz w prawo", "pierwszy rzad w lewo", "kolejne rzedy co 2", "dojscie do rogu",
        "gorne warstwy", "sprzatanie", "powrot", "czekanie na odnowienie", "marsz do kolejnego generatora"
    };

    private final Config cfg;
    private final List<BlockPos> stands = new ArrayList<>(); // [0] = start 1. generatora, reszta z okna ustawien
    private int curGen;
    private double travelX, travelZ;
    private boolean travelXFirst;   // marsz kardynalny: najpierw KROTSZA os (X lub Z), potem dluzsza
    private Direction detourSide;   // obchodzenie sciany: kierunek bocznego marszu (null = brak)
    private Direction detourGoal;   // kierunek celu, ktory obchodzimy
    private Direction lastSide;     // ostatnio wybrana strona obchodzenia
    private int detourFlips;        // ile razy zmieniono strone obchodzenia
    private int blockedTicks;       // ile ticków pchamy sie w przeszkode bez ruchu
    private Direction curDir;         // kierunek, w ktorym postac aktualnie patrzy/idzie podczas marszu
    private Direction turnTo;         // kierunek, w ktory sie wlasnie skreca
    private int turnState;            // 0 = brak skretu, 1 = centrowanie na bloku przed skretem, 2 = obrot glowy
    private int centerTicks;
    private int centerStable;       // ile ticków z rzedu postac stoi nieruchomo na srodku (centerOn)
    private double turnCX, turnCZ;  // srodek bloku, na ktorym centrujemy sie przed skretem
    private int arriveWait;         // ile ticków jestesmy przy celu, ale na zlej wysokosci (np. przed podestem)
    private double lastTx, lastTz;
    private static final int HOME_END = 0, HOME_NEXT = 1;
    private int homeThen;           // po powrocie na blok startowy: koniec / marsz do nastepnego generatora
    private double retX, retZ;      // punkt, do ktorego wracamy na koniec generatora
    private int travelThen;
    private boolean fallbackDone;   // w tym cyklu juz raz poszlismy do "najmniej wykopanego"
    private boolean forceVisit;      // idziemy do generatora mimo przekroczenia progu (tryb "least") - bez ponownego pomijania
    private final java.util.Random rnd = new java.util.Random();

    private boolean active;
    private BlockPos start;
    private BlockPos standPos;      // blok, na ktorym stoisz w chwili /dig start
    private Direction fwd, right;
    private float fwdYaw;
    private int length, width, height;
    private int phase;
    private int preState;           // krok fazy 0 (wejscie)
    private int sweepState;         // krok faz 1-2: 0 marsz do przodu, 1 centrowanie + kat, 2 przejscie z kopaniem
    private boolean dirRight;       // kierunek NASTEPNEGO przejscia (true = w prawo)
    private int rowDir = 1;         // kierunek marszu po rzedach: 1 = do przodu, -1 = z powrotem
    private int rowStep = ROW_STEP; // co ile rzedow stajemy na przejscie
    private int sweepRepeat;        // ile razy powtorzono faze 2
    private int cornerState;        // krok fazy 2: 0 marsz do rogu i centrowanie, 1 obrot glowy w gore
    private int rowA;               // rzad (0 = przednia krawedz), na ktorym stoi postac w fazie 1
    private int advanceTo;          // rzad, do ktorego idziemy w kroku 4 fazy 1
    private int finishTicks;        // ile ticków dokancza blok pod celownikiem na koncu przejscia
    private int wpIdx, pass;
    private int[][] wps;
    private double homeX, homeZ;
    private float homeYaw, homePitch;
    private int homeState;
    private int cycle = 1;
    private boolean yawLocked;
    private float lookYaw;
    private BlockPos curTarget;
    private int settleTicks;
    private int passes;
    private float sentYaw, sentPitch; // rotacja z poczatku ticka = ta, ktora serwer juz zna
    private int tickCounter, walkTicks, stuckTicks, progressTicks, lastKey;

    private long lastRepair;
    private final long[] lastTimer = new long[3];

    private int eatState, eatTicks, eatCooldown, prevSlot;
    private boolean noFoodWarned;

    public Digger(Config cfg) {
        this.cfg = cfg;
    }

    public boolean isActive() {
        return active;
    }

    public String status() {
        if (!active) return "Nieaktywny.";
        String detail = "";
        if (phase == PH_ENTRY) detail = preState == 0 ? ", centrowanie i ustawianie kata" : ", marsz w prawo";
        else if (phase == PH_SWEEP || phase == PH_ROWS) detail = ", rzad " + rowA + "/" + (length - 1) + ", krok " + (sweepState + 1) + "/3";
        else if (phase == PH_UPPER && wps != null) detail = ", punkt " + wpIdx + "/" + wps.length;
        else if (phase == PH_WAIT) detail = " (cykl " + cycle + ")";
        else if (phase == PH_TRAVEL) detail = ", cel " + (int) travelX + " " + (int) travelZ;
        String gen = stands.size() > 1 ? "generator " + (curGen + 1) + "/" + stands.size() + ", " : "";
        return "Aktywny: " + gen + length + "x" + width + "x" + height + ", faza " + phase + " (" + PH_NAMES[phase] + ")" + detail;
    }

    public void begin(LocalPlayer p, int l, int w, int h, List<BlockPos> extraStands) {
        // yaw: 0 = poludnie, 90 = zachod, 180 = polnoc, 270 = wschod
        Direction[] hor = {Direction.SOUTH, Direction.WEST, Direction.NORTH, Direction.EAST};
        int q = Mth.floor(p.getYRot() / 90.0 + 0.5) & 3;
        fwd = hor[q];
        right = hor[(q + 1) & 3];
        fwdYaw = q * 90f;
        homeX = p.getX();
        homeZ = p.getZ();
        homeYaw = p.getYRot();
        homePitch = p.getXRot();
        homeState = 0;
        cycle = 1;
        fallbackDone = false;
        forceVisit = false;
        stands.clear();
        stands.add(p.blockPosition()); // generator 1: stoisz w LEWYM rogu, twarza w kierunku kopania
        if (extraStands != null) stands.addAll(extraStands);
        setGenerator(0);
        length = l;
        width = w;
        height = h;
        resetCycleState();
        eatState = 0;
        eatCooldown = 0;
        noFoodWarned = false;
        long now = System.currentTimeMillis();
        lastRepair = now;
        for (int i = 0; i < 3; i++) lastTimer[i] = now;
        active = true;
    }

    /** Ustawia biezacy generator: standPos = blok startowy, start = komorka (0,0) obszaru (AREA_AHEAD blokow przed nim). */
    private void setGenerator(int i) {
        curGen = i;
        standPos = stands.get(i);
        start = standPos.relative(fwd, AREA_AHEAD);
    }

    /** Zerowanie stanu na poczatek cyklu (start i kazdy restart petli). */
    private void resetCycleState() {
        phase = PH_ENTRY;
        preState = 0;
        sweepState = 0;
        cornerState = 0;
        rowA = -AREA_AHEAD; // rzad, na ktorym stoimy w fazie 0 (0 = pierwszy rzad obszaru)
        dirRight = false;
        rowDir = 1;
        rowStep = ROW_STEP;
        sweepRepeat = 0;
        advanceTo = 0;
        finishTicks = 0;
        wpIdx = 0;
        pass = 0;
        wps = null;
        curTarget = null;
        tickCounter = 0;
        walkTicks = 0;
        settleTicks = 0;
        passes = 0;
        stuckTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        homeState = 0;
    }

    public void stop(Minecraft mc, String msg) {
        boolean wasActive = active;
        active = false;
        if (mc.options != null) {
            releaseMove(mc);
            if (eatState != 0) {
                mc.options.keyUse.setDown(false);
                if (mc.player != null) mc.player.getInventory().setSelectedSlot(prevSlot);
                eatState = 0;
            }
        }
        if (mc.player != null && (wasActive || msg != null)) {
            mc.player.displayClientMessage(Component.literal("[AreaDigger] " + msg), false);
        }
    }

    private void releaseMove(Minecraft mc) {
        mc.options.keyShift.setDown(false);
        mc.options.keyUp.setDown(false);
        mc.options.keyDown.setDown(false);
        mc.options.keyLeft.setDown(false);
        mc.options.keyRight.setDown(false);
        mc.options.keySprint.setDown(false);
        mc.options.keyAttack.setDown(false);
        mc.options.keyJump.setDown(false);
    }

    public void tick(Minecraft mc) {
        if (!active) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) {
            active = false;
            return;
        }
        sentYaw = p.getYRot();
        sentPitch = p.getXRot();
        releaseMove(mc);
        // otwarte okno = pauza; wyjatek: automatyczny ekran pauzy po przelaczeniu na inne okno (praca w tle)
        if (mc.screen != null && !(mc.screen instanceof PauseScreen && !mc.isWindowActive())) return;
        if (!p.isAlive() || p.getHealth() < 6f) {
            stop(mc, "Za malo HP - stop.");
            return;
        }

        runTimers(p);
        if (handleEat(mc, p)) return;
        handleRepair(p);

        tickCounter++;
        yawLocked = phase == PH_ENTRY; // tylko wejscie kopie z zablokowanym yaw (przez mine())
        switch (phase) {
            case PH_ENTRY -> phaseEntry(mc, p);
            case PH_SWEEP, PH_ROWS -> phaseSweep(mc, p);
            case PH_CORNER -> phaseCorner(mc, p);
            case PH_UPPER -> phaseUpper(mc, p);
            case PH_CLEAN -> phaseCleanup(mc, p);
            case PH_HOME -> phaseHome(mc, p);
            case PH_TRAVEL -> phaseTravel(mc, p);
            default -> phaseWait(mc, p);
        }
    }

    // ------------------------------------------------------------ wspolrzedne

    /** Odleglosc "do przodu" od srodka komorki startowej. */
    private double sCoord(LocalPlayer p) {
        return (p.getX() - (start.getX() + 0.5)) * fwd.getStepX()
            + (p.getZ() - (start.getZ() + 0.5)) * fwd.getStepZ();
    }

    /** Odleglosc "w prawo" od srodka komorki startowej. */
    private double tCoord(LocalPlayer p) {
        return (p.getX() - (start.getX() + 0.5)) * right.getStepX()
            + (p.getZ() - (start.getZ() + 0.5)) * right.getStepZ();
    }

    /** Komorka obszaru: a = 0..length-1 (w glab), b = 0..width-1 (w prawo), poziom stop gracza.
     *  Komorka (0,0) to ta, w ktorej stoisz przy starcie (lewy rog). */
    private BlockPos areaCell(int a, int b) {
        return start.relative(fwd, a).relative(right, b);
    }

    private void checkProgress(Minecraft mc, int key) {
        if (key != lastKey) {
            lastKey = key;
            progressTicks = 0;
        } else if (++progressTicks > 1800) {
            stop(mc, "Brak postepu przez 90 s - stop.");
        }
    }

    private float rightYaw() {
        return Mth.wrapDegrees(fwdYaw + 90f);
    }

    private boolean allAir(Level level, List<BlockPos> blocks) {
        for (BlockPos b : blocks) {
            if (!level.getBlockState(b).isAir()) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ faza 0 (ustawienie + marsz w prawo)

    /**
     * Faza 0, krok 0: centruje sie na srodku bloku, na ktorym stoi (ostatnie centymetry na shifcie) i plynnie
     * ustawia kat patrzenia: yaw = kierunek kopania, pitch PH0_PITCH.
     * Krok 1: idzie w PRAWO (przy tym samym, nieruchomym kacie) do ostatniej kolumny obszaru i caly czas kopie
     * blok pod celownikiem; na koncu dokopuje to, co jeszcze jest pod celownikiem -> faza 1.
     */
    private void phaseEntry(Minecraft mc, LocalPlayer p) {
        lookYaw = fwdYaw;
        if (preState == 0) {
            checkProgress(mc, 500000);
            if (tickCounter % 20 == 0) {
                p.displayClientMessage(Component.literal("Faza 0: centrowanie i ustawianie kata "
                    + fwdYaw + " / " + PH0_PITCH), true);
            }
            Vec3 c = Vec3.atBottomCenterOf(standPos);
            double dx = c.x - p.getX();
            double dz = c.z - p.getZ();
            double dist = Math.sqrt(dx * dx + dz * dz);
            smoothLook(p, fwdYaw, PH0_PITCH);
            if (dist >= 0.05) {
                if (dist < 0.6) mc.options.keyShift.setDown(true); // ostatnie centymetry na shifcie
                moveToward(mc, p, dx, dz, false);
                if (++walkTicks > 600) stop(mc, "Nie moge wycentrowac sie na bloku - stop.");
                return;
            }
            float dyaw = Mth.wrapDegrees(fwdYaw - p.getYRot());
            if (Math.abs(dyaw) < 0.3f && Math.abs(PH0_PITCH - p.getXRot()) < 0.3f) {
                p.setYRot(p.getYRot() + dyaw); // dokladnie zadany kat
                p.setXRot(PH0_PITCH);
                preState = 1;
                walkTicks = 0;
                settleTicks = 0;
                finishTicks = 0;
                progressTicks = 0;
                lastKey = -1;
            }
            return;
        }
        // krok 1: marsz w prawo pod stalym katem, kopie blok pod celownikiem
        double t = tCoord(p);
        checkProgress(mc, 501000 + (int) Math.floor(t));
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 0: w prawo, kolumna "
                + (int) Math.floor(t + 0.5) + " -> " + (width - 1)), true);
        }
        digCrosshair(mc, p);
        if (!active) return;
        if (!approachT(mc, p, width - 1)) {
            if (++walkTicks > 1200) stop(mc, "Utknal podczas marszu w prawo - stop.");
            return;
        }
        if (finishTicks < FINISH_TICKS && crosshairOnBlock(mc, p)) { // dokop to, co jeszcze pod celownikiem
            finishTicks++;
            return;
        }
        startPhase1(p);
    }

    // ------------------------------------------------------------------ faza 1 i 2 (rzedy)

    /** Czy w calym obszarze na poziomie nog i glowy (2 dolne warstwy) nie ma juz zadnych blokow. */
    private boolean lowerLayersClear(Level level) {
        int lowLayers = Math.min(2, height);
        for (int y = 0; y < lowLayers; y++) {
            for (int a = 0; a < length; a++) {
                for (int b = 0; b < width; b++) {
                    if (!level.getBlockState(areaCell(a, b).above(y)).isAir()) return false;
                }
            }
        }
        return true;
    }

    /**
     * Koniec calego przelotu po rzedach (doszlismy na ostatni rzad albo wrocilismy do rzedu 0). Sprawdza obszar:
     * pusto na poziomie nog i glowy -> faza 3; nie pusto -> powtorka fazy 2 w druga strone (co REPEAT_STEP rzedow),
     * max MAX_SWEEP_REPEATS razy (potem idzie dalej, a faza sprzatania dokopie reszte).
     */
    private void endOfSweep(Minecraft mc, LocalPlayer p) {
        if (lowerLayersClear(mc.level)) {
            startCorner(mc, p);
            return;
        }
        if (sweepRepeat >= MAX_SWEEP_REPEATS) {
            p.displayClientMessage(Component.literal("[AreaDigger] Po " + MAX_SWEEP_REPEATS
                + " powtorzeniach fazy 2 na poziomie nog/glowy nadal sa bloki - ide dalej (reszte dokopie sprzatanie)."), false);
            startCorner(mc, p);
            return;
        }
        sweepRepeat++;
        rowDir = -rowDir;
        rowStep = REPEAT_STEP;
        advanceTo = Mth.clamp(rowA + rowDir * rowStep, 0, length - 1);
        p.displayClientMessage(Component.literal("[AreaDigger] Na poziomie nog/glowy nadal sa bloki - powtarzam faze 2 ("
            + sweepRepeat + "/" + MAX_SWEEP_REPEATS + "), " + (rowDir > 0 ? "do przodu" : "z powrotem") + "."), false);
        sweepNext(0);
    }

    /** Przechodzi do nastepnego kroku faz 1-2 i zeruje liczniki. */
    private void sweepNext(int state) {
        sweepState = state;
        walkTicks = 0;
        settleTicks = 0;
        finishTicks = 0;
        progressTicks = 0;
        lastKey = -1;
    }

    /** Koniec fazy 0 -> faza 1: o 1 rzad do przodu, a potem przejscie w LEWO. */
    private void startPhase1(LocalPlayer p) {
        phase = PH_SWEEP;
        advanceTo = Math.min(rowA + 1, length - 1);
        dirRight = false; // faza 1: w lewo
        rowDir = 1;
        rowStep = ROW_STEP;
        sweepRepeat = 0;
        curTarget = null;
        tickCounter = 0;
        stuckTicks = 0;
        sweepNext(0);
        p.displayClientMessage(Component.literal("[AreaDigger] Faza 0 gotowa - faza 1: 1 blok do przodu i w lewo."), false);
    }

    /**
     * Fazy 1 i 2, kroki:
     *  0 marsz do przodu do rzedu advanceTo (kopie tylko to, co blokuje droge),
     *  1 centrowanie na srodku bloku + plynne ustawienie kata (yaw = kierunek kopania, pitch SWEEP_PITCH);
     *    jesli to ostatni rzad obszaru - koniec,
     *  2 przejscie w strone dirRight z kopaniem bloku pod celownikiem; potem zmiana kierunku i krok 0.
     * Faza 1 = pierwsze przejscie (1 rzad do przodu, w lewo). Faza 2 = kolejne (co ROW_STEP rzedy, na zmiane prawo/lewo).
     */
    private void phaseSweep(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        int holdCol = dirRight ? 0 : width - 1; // koniec, na ktorym teraz stoimy (tam, gdzie skonczylo sie poprzednie przejscie)
        switch (sweepState) {
            case 0: {
                double s = sCoord(p);
                double t = tCoord(p);
                checkProgress(mc, 514000 + advanceTo * 10 + (int) Math.floor(s * 2));
                if (tickCounter % 20 == 0) {
                    p.displayClientMessage(Component.literal("Faza " + phase + ": marsz " + (rowDir > 0 ? "do przodu" : "z powrotem") + ", rzad " + rowA
                        + " -> " + advanceTo + " (jestem na " + String.format("%.1f", s) + ")"), true);
                }
                boolean arrived = rowDir > 0 ? s >= advanceTo - 0.45 : s <= advanceTo + 0.45;
                if (arrived) { // prawie na miejscu - dokladne wycentrowanie robi krok 1
                    rowA = advanceTo;
                    sweepNext(1);
                    return;
                }
                // jesli w komorce tuz przed nami stoi blok (nogi/glowa), zatrzymujemy sie i go kopiemy
                int curA = (int) Math.floor(s + 0.5);
                int curB = Mth.clamp((int) Math.floor(t + 0.5), 0, width - 1);
                BlockPos blocker = null;
                int nextA = curA + rowDir;
                if (nextA >= 0 && nextA < length) {
                    int low = Math.min(2, height);
                    for (int y = 0; y < low && blocker == null; y++) {
                        BlockPos bp = areaCell(nextA, curB).above(y);
                        if (!level.getBlockState(bp).isAir()) blocker = bp;
                    }
                }
                if (++walkTicks > 1200) {
                    stop(mc, "Utknal podczas marszu do przodu - stop.");
                    return;
                }
                if (blocker != null) {
                    mine(mc, p, blocker, false);
                    return;
                }
                double lat = Mth.clamp((holdCol - t) * 2.0, -0.6, 0.6); // trzymaj sie swojej krawedzi obszaru
                moveToward(mc, p, fwd.getStepX() * rowDir + right.getStepX() * lat,
                    fwd.getStepZ() * rowDir + right.getStepZ() * lat, false);
                return;
            }
            case 1: {
                // idealnie na srodek komorki (rzad rowA, kolumna holdCol) i kat jak na zdjeciu
                checkProgress(mc, 510000 + rowA);
                Vec3 c = Vec3.atBottomCenterOf(areaCell(rowA, holdCol));
                double dx = c.x - p.getX();
                double dz = c.z - p.getZ();
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (tickCounter % 20 == 0) {
                    p.displayClientMessage(Component.literal("Faza " + phase + ": rzad " + rowA
                        + ", centrowanie i kat " + fwdYaw + " / " + SWEEP_PITCH), true);
                }
                smoothLook(p, fwdYaw, SWEEP_PITCH);
                if (dist >= 0.05) {
                    if (dist < 0.6) mc.options.keyShift.setDown(true); // ostatnie centymetry na shifcie
                    moveToward(mc, p, dx, dz, false);
                    if (++walkTicks > 1200) stop(mc, "Nie moge wycentrowac sie na bloku - stop.");
                    return;
                }
                float dyaw = Mth.wrapDegrees(fwdYaw - p.getYRot());
                if (Math.abs(dyaw) < 0.3f && Math.abs(SWEEP_PITCH - p.getXRot()) < 0.3f) {
                    p.setYRot(p.getYRot() + dyaw); // dokladny kat
                    p.setXRot(SWEEP_PITCH);
                    if (rowDir > 0 && rowA >= length - 1) { // doszlismy na ostatni rzad - sprawdz obszar
                        endOfSweep(mc, p);
                        return;
                    }
                    sweepNext(2);
                }
                return;
            }
            default: {
                // kat nieruchomy, idzie w strone dirRight bez zatrzymywania do konca obszaru i caly czas kopie
                // blok pod celownikiem (bez klawisza myszy - dziala tez w tle)
                int tgt = dirRight ? width - 1 : 0;
                double t = tCoord(p);
                checkProgress(mc, 511000 + rowA * 100 + (int) Math.floor(t));
                if (tickCounter % 20 == 0) {
                    p.displayClientMessage(Component.literal("Faza " + phase + ": rzad " + rowA + ", "
                        + (dirRight ? "w prawo" : "w lewo") + ", kolumna " + (int) Math.floor(t + 0.5)
                        + " -> " + tgt), true);
                }
                digCrosshair(mc, p);
                if (!active) return;
                if (!approachT(mc, p, tgt)) {
                    if (++walkTicks > 800) stop(mc, "Utknal podczas przejscia - stop.");
                    return;
                }
                if (finishTicks < FINISH_TICKS && crosshairOnBlock(mc, p)) { // dokop to, co jeszcze pod celownikiem
                    finishTicks++;
                    return;
                }
                passes++;
                dirRight = !dirRight;
                // sprawdzenie po kazdym przejsciu: pusto na poziomie nog i glowy -> od razu faza 3
                if (lowerLayersClear(level)) {
                    startCorner(mc, p);
                    return;
                }
                if (phase == PH_SWEEP) {
                    phase = PH_ROWS;
                    p.displayClientMessage(Component.literal("[AreaDigger] Faza 1 gotowa - faza 2: co "
                        + ROW_STEP + " bloki do przodu, na zmiane w prawo i w lewo, az obszar bedzie pusty."), false);
                }
                if (rowDir < 0 && rowA <= 0) { // wrocilismy do rzedu 0 - koniec przelotu
                    endOfSweep(mc, p);
                    return;
                }
                advanceTo = Mth.clamp(rowA + rowDir * rowStep, 0, length - 1);
                sweepNext(0);
            }
        }
    }

    // ------------------------------------------------------------------ faza 2 (daleki prawy rog)

    private void startCorner(Minecraft mc, LocalPlayer p) {
        curTarget = null;
        walkTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        tickCounter = 0;
        if (height <= 2) { // nie ma gornych warstw
            goCleanup();
            return;
        }
        phase = PH_CORNER;
        cornerState = 0;
        p.displayClientMessage(Component.literal("[AreaDigger] Na poziomie glowy i nog nie ma juz blokow - "
            + "ide do dalekiego prawego rogu (przejsc: " + passes + ")."), false);
    }

    private void goCleanup() {
        phase = PH_CLEAN;
        curTarget = null;
        walkTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        tickCounter = 0;
    }

    /**
     * Faza 3: idzie do dalekiego prawego rogu (ostatni rzad, ostatnia kolumna), centruje sie na srodku bloku
     * (ostatnie centymetry na shifcie) i plynnie ustawia glowe idealnie w gore -> faza 3.
     */
    private void phaseCorner(Minecraft mc, LocalPlayer p) {
        Vec3 c = Vec3.atBottomCenterOf(areaCell(length - 1, width - 1));
        double dx = c.x - p.getX();
        double dz = c.z - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        checkProgress(mc, 520000 + cornerState);
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 3: " + (cornerState == 0
                ? "ide do dalekiego prawego rogu" : "patrze w gore")), true);
        }
        if (cornerState == 0) {
            smoothLook(p, fwdYaw, 0f);
            if (dist < 0.05) {
                walkTicks = 0;
                cornerState = 1;
                return;
            }
            if (dist < 0.6) mc.options.keyShift.setDown(true);
            moveToward(mc, p, dx, dz, dist > 4.0 && p.getFoodData().getFoodLevel() > 6);
            if (++walkTicks > 1500) stop(mc, "Nie moge dojsc do dalekiego prawego rogu - stop.");
            return;
        }
        // stan 1: stoimy w rogu, glowa plynnie idzie prosto w gore
        if (dist > 0.2) { // zepchnieto nas - wycentruj jeszcze raz
            cornerState = 0;
            walkTicks = 0;
            return;
        }
        mc.options.keyShift.setDown(true);
        smoothLook(p, fwdYaw, -90f);
        float dyaw = Mth.wrapDegrees(fwdYaw - p.getYRot());
        if (Math.abs(dyaw) < 0.6f && Math.abs(-90f - p.getXRot()) < 0.6f) {
            p.setYRot(p.getYRot() + dyaw);
            p.setXRot(-90f); // dokladnie w gore
            beginUpper(mc, p);
        }
    }

    // ------------------------------------------------------------------ faza 3 (gorne warstwy)

    private void beginUpper(Minecraft mc, LocalPlayer p) {
        curTarget = null;
        if (height <= 2) {
            goCleanup();
            return;
        }
        // trasa: wezyk po wszystkich rzedach (od dalekiego konca), kazdy rzad = 2 punkty (poczatek, koniec)
        wps = new int[length * 2][2];
        boolean highB = tCoord(p) > (width - 1) / 2.0;
        int n = 0;
        for (int k = 0; k < length; k++) {
            int a = length - 1 - k;
            int startB = ((k % 2 == 0) == highB) ? width - 1 : 0;
            wps[n][0] = a;
            wps[n][1] = startB;
            n++;
            wps[n][0] = a;
            wps[n][1] = width - 1 - startB;
            n++;
        }
        wpIdx = 0;
        pass = 0;
        phase = PH_UPPER;
        walkTicks = 0;
        stuckTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        tickCounter = 0;
    }

    /** Czy w rzedzie a zostaly jakies bloki w gornych warstwach. */
    private boolean rowHasBlocks(Level level, int a) {
        int lowLayers = Math.min(2, height);
        for (int b = 0; b < width; b++) {
            for (int y = lowLayers; y < height; y++) {
                if (!level.getBlockState(areaCell(a, b).above(y)).isAir()) return true;
            }
        }
        return false;
    }

    private boolean upperLeft(Level level) {
        for (int a = 0; a < length; a++) {
            if (rowHasBlocks(level, a)) return true;
        }
        return false;
    }

    /** Gorne bloki w kolumnie dokladnie nad graczem (tylko to kopiemy w fazie 2). */
    private List<BlockPos> columnAbove(LocalPlayer p) {
        int lowLayers = Math.min(2, height);
        List<BlockPos> cands = new ArrayList<>();
        int dxs = p.getBlockX() - start.getX();
        int dzs = p.getBlockZ() - start.getZ();
        int a = dxs * fwd.getStepX() + dzs * fwd.getStepZ();
        int b = dxs * right.getStepX() + dzs * right.getStepZ();
        if (a < 0 || a >= length || b < 0 || b >= width) return cands;
        BlockPos c = areaCell(a, b);
        for (int y = lowLayers; y < height; y++) cands.add(c.above(y));
        return cands;
    }

    /**
     * Faza 3: glowa zablokowana prosto w gore (bez obracania), postac chodzi wezykiem po calym obszarze
     * (przod/tyl/lewo/prawo, bez zatrzymywania) i kopie tylko bloki bezposrednio nad soba.
     * Jesli po calej trasie cos zostalo, idzie trase jeszcze raz w druga strone (max 8 dodatkowych
     * przejsc), a reszte zbierze faza 3.
     */
    private void phaseUpper(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        double dx, dz;
        while (true) {
            if (wpIdx >= wps.length) {
                if (pass < 8 && upperLeft(level)) {
                    for (int i = 0, k = wps.length - 1; i < k; i++, k--) {
                        int[] tmp = wps[i];
                        wps[i] = wps[k];
                        wps[k] = tmp;
                    }
                    wpIdx = 0;
                    pass++;
                    walkTicks = 0;
                    curTarget = null;
                    continue;
                }
                goCleanup();
                return;
            }
            if (!rowHasBlocks(level, wps[wpIdx][0])) { // pusty rzad - pomijamy
                wpIdx++;
                walkTicks = 0;
                continue;
            }
            Vec3 c = Vec3.atBottomCenterOf(areaCell(wps[wpIdx][0], wps[wpIdx][1]));
            dx = c.x - p.getX();
            dz = c.z - p.getZ();
            if (Math.sqrt(dx * dx + dz * dz) < 0.4) { // doszlismy - idziemy dalej
                wpIdx++;
                walkTicks = 0;
                continue;
            }
            break;
        }
        checkProgress(mc, 100000 + pass * 1000 + wpIdx);
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 4: punkt " + (wpIdx + 1) + "/" + wps.length
                + (pass > 0 ? "  (przejscie " + (pass + 1) + ")" : "")), true);
        }

        // glowa: prosto w gore, kierunek zablokowany; ruch klawiszami wzgledem tego kierunku
        smoothLook(p, fwdYaw, -90f);
        moveToward(mc, p, dx, dz, p.getFoodData().getFoodLevel() > 6);
        if (++walkTicks > 600) {
            stop(mc, "Utknal w drodze do punktu " + wpIdx + " - stop.");
            return;
        }

        BlockPos target = pick(mc, p, columnAbove(p));
        if (target != null) mine(mc, p, target, true);
    }

    // ------------------------------------------------------------------ faza 3

    private BlockPos findLeftover(Level level) {
        for (int y = 0; y < height; y++) {
            for (int a = 0; a < length; a++) {
                for (int b = 0; b < width; b++) {
                    BlockPos pos = areaCell(a, b).above(y);
                    if (!level.getBlockState(pos).isAir()) return pos;
                }
            }
        }
        return null;
    }

    /** Powrot na blok startowy biezacego generatora (po wykopanym obszarze); potem koniec albo marsz do nastepnego. */
    private void beginHome(int then) {
        phase = PH_HOME;
        homeState = 0;
        homeThen = then;
        if (curGen == 0 && then == HOME_END) { // koncowy powrot: dokladnie tam, gdzie stala postac przy /dig start
            retX = homeX;
            retZ = homeZ;
        } else { // przed marszem do kolejnego generatora: idealny srodek bloku startowego
            retX = standPos.getX() + 0.5;
            retZ = standPos.getZ() + 0.5;
        }
        walkTicks = 0;
        curTarget = null;
        progressTicks = 0;
        lastKey = -1;
    }

    private void phaseCleanup(Minecraft mc, LocalPlayer p) {
        BlockPos left = findLeftover(mc.level);
        if (left == null) {
            if (stands.size() > 1) {
                p.displayClientMessage(Component.literal("[AreaDigger] Generator " + (curGen + 1)
                    + " gotowy - wracam na blok, na ktorym zaczalem."), false);
                beginHome(HOME_NEXT);
                return;
            }
            beginHome(HOME_END); // wszystko wykopane - wracamy na miejsce startu
            return;
        }
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 5: sprzatam " + left.toShortString()), true);
        }
        Vec3 c = Vec3.atCenterOf(left);
        Vec3 eye = p.getEyePosition();
        if (c.distanceToSqr(eye) <= 3.5 * 3.5) {
            walkTicks = 0;
            if (curTarget == null || !curTarget.equals(left)) curTarget = left;
            mine(mc, p, left, false);
        } else {
            double dx = c.x - p.getX();
            double dz = c.z - p.getZ();
            float yaw = (float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
            smoothLook(p, yaw, 10f);
            moveToward(mc, p, dx, dz, false);
            if (++walkTicks > 400) {
                stop(mc, "Nie moge dojsc do bloku " + left.toShortString() + " - stop.");
            }
        }
    }

    // ------------------------------------------------------------------ marsz miedzy generatorami

    /**
     * Procent PUSTYCH blokow (powietrza) w calym generatorze i (dlugosc x szerokosc x wysokosc).
     * -1 = nie wszystkie chunki generatora sa zaladowane (klient widzi tam wtedy samo powietrze) - brak danych.
     */
    private int emptyPercent(Level level, int i) {
        BlockPos st = stands.get(i).relative(fwd, AREA_AHEAD);
        long empty = 0;
        long total = (long) length * width * height;
        for (int a = 0; a < length; a++) {
            for (int b = 0; b < width; b++) {
                BlockPos col = st.relative(fwd, a).relative(right, b);
                if (!level.hasChunkAt(col)) return -1;
                for (int y = 0; y < height; y++) {
                    if (level.getBlockState(col.above(y)).isAir()) empty++;
                }
            }
        }
        return (int) (empty * 100 / total);
    }

    /** Raport do /dig gens: ile % kazdego generatora jest puste. */
    public List<String> generatorsReport(Minecraft mc) {
        List<String> out = new ArrayList<>();
        if (stands.isEmpty() || mc.level == null || fwd == null) {
            out.add("Brak danych - najpierw uruchom /dig start.");
            return out;
        }
        for (int i = 0; i < stands.size(); i++) {
            int pct = emptyPercent(mc.level, i);
            out.add("Generator " + (i + 1) + " (" + stands.get(i).toShortString() + "): "
                + (pct < 0 ? "brak danych (chunki niezaladowane)" : pct + "% wykopane (puste bloki), " + (100 - pct) + "% pelne"));
        }
        return out;
    }

    /**
     * Wybiera nastepny generator po biezacym: pierwszy, ktory nie jest wykopany w wiecej niz skipPercent % (albo ktorego
     * nie da sie ocenic z daleka - wtedy sprawdzi sie po dojsciu). Gdy wszystkie pozostale sa pominiete: tryb "least" idzie
     * (raz na cykl) do najmniej wykopanego, inaczej zwraca -1 = powrot na start.
     */
    private int pickNextGenerator(Level level, LocalPlayer p) {
        forceVisit = false;
        int least = -1;
        int leastPct = 101;
        for (int i = curGen + 1; i < stands.size(); i++) {
            int pct = emptyPercent(level, i);
            if (pct < 0 || pct <= cfg.skipPercent) return i;
            p.displayClientMessage(Component.literal("[AreaDigger] Generator " + (i + 1) + " jest wykopany w " + pct
                + "% (prog " + cfg.skipPercent + "%) - pomijam."), false);
            if (pct < leastPct) {
                leastPct = pct;
                least = i;
            }
        }
        if (least >= 0 && cfg.skipFallbackLeast && !fallbackDone) {
            fallbackDone = true;
            forceVisit = true;
            p.displayClientMessage(Component.literal("[AreaDigger] Wszystkie pozostale generatory sa mocno wykopane - ide do tego, "
                + "ktory ma najwiecej pelnych blokow: generator " + (least + 1) + " (" + leastPct + "% wykopany)."), false);
            return least;
        }
        return -1;
    }

    /** Po skonczeniu (lub pominieciu) generatora: idzie do nastepnego wybranego albo wraca na pozycje startowa. */
    private void goToNextOrHome(Minecraft mc, LocalPlayer p) {
        int next = pickNextGenerator(mc.level, p);
        if (next >= 0) {
            p.displayClientMessage(Component.literal("[AreaDigger] Ide do generatora " + (next + 1) + "."), false);
            setGenerator(next);
            Vec3 c = Vec3.atBottomCenterOf(standPos);
            beginTravel(c.x, c.z, TRAVEL_NEXT_GEN);
        } else {
            p.displayClientMessage(Component.literal("[AreaDigger] Wracam na pozycje startowa 1. generatora."), false);
            setGenerator(0);
            beginTravel(homeX, homeZ, TRAVEL_HOME);
        }
    }

    private void beginTravel(double x, double z, int then) {
        phase = PH_TRAVEL;
        travelX = x;
        travelZ = z;
        travelThen = then;
        LocalPlayer tp = Minecraft.getInstance().player;
        travelXFirst = tp == null || Math.abs(x - tp.getX()) <= Math.abs(z - tp.getZ()); // X pierwsze, gdy X jest krotsza osia
        detourSide = null;
        detourGoal = null;
        detourFlips = 0;
        blockedTicks = 0;
        arriveWait = 0;
        curDir = null;
        turnTo = null;
        turnState = 0;
        centerTicks = 0;
        lastTx = tp == null ? 0 : tp.getX();
        lastTz = tp == null ? 0 : tp.getZ();
        curTarget = null;
        walkTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        tickCounter = 0;
    }

    /**
     * Marsz do (travelX, travelZ) z bloku startowego: ruch kardynalny (glowa tylko 0/90/180/270 stopni, obrot plynny),
     * najpierw krotsza os, potem dluzsza. Skok na bloki do 1 wysokosci; sciana nie do przeskoczenia = skret o 90 stopni
     * i marsz wzdluz niej, az droga w kierunku celu bedzie wolna. Gdy nic nie pomaga (90 s bez postepu) - powrot na start.
     */
    private void phaseTravel(Minecraft mc, LocalPlayer p) {
        double dx = travelX - p.getX();
        double dz = travelZ - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        // brak zblizenia sie do celu o choc 1 blok przez 90 s = utknelismy
        int tkey = 800000 + (int) dist;
        if (tkey != lastKey) {
            lastKey = tkey;
            progressTicks = 0;
        } else if (++progressTicks > 1800) {
            travelStuck(mc, p);
            return;
        }
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Marsz [v22, dokladne centrowanie] do " + (int) Math.floor(travelX) + " "
                + (int) Math.floor(travelZ) + ", jeszcze " + (int) dist + " blokow"), true);
        }
        // marsz do generatora konczy sie dopiero, gdy stoimy DOKLADNIE na bloku o wspolrzednych X Y Z (z Y wlacznie);
        // potem faza 0 centruje postac na srodku tego bloku. Przy samym powrocie na start wystarczy zblizenie.
        boolean inColumn = travelThen == TRAVEL_NEXT_GEN && Math.abs(dx) <= 0.5 && Math.abs(dz) <= 0.5;
        boolean arrived;
        if (travelThen == TRAVEL_NEXT_GEN) {
            arrived = p.onGround() && p.blockPosition().equals(standPos);
            if (inColumn && p.onGround() && !arrived && ++arriveWait == 100) {
                p.displayClientMessage(Component.literal("[AreaDigger] Stoje w kolumnie X Z generatora " + (curGen + 1)
                    + ", ale na Y=" + p.blockPosition().getY() + ", a w oknie jest Y=" + standPos.getY()
                    + ". Sprawdz wspolrzedne (F3, linia 'Block:' - blok, w ktorym stoja stopy). Bez zgodnego Y nie zaczne kopania."), false);
            }
        } else {
            arrived = dist < 0.8;
        }
        if (arrived) {
            if (travelThen == TRAVEL_NEXT_GEN) {
                setGenerator(curGen);
                if (!forceVisit) { // po dojsciu chunki sa juz zaladowane - dokladne sprawdzenie, czy generator nie jest wykopany
                    int pct = emptyPercent(mc.level, curGen);
                    if (pct > cfg.skipPercent) {
                        p.displayClientMessage(Component.literal("[AreaDigger] Generator " + (curGen + 1) + " jest wykopany w "
                            + pct + "% (prog " + cfg.skipPercent + "%) - pomijam."), false);
                        goToNextOrHome(mc, p);
                        return;
                    }
                }
                forceVisit = false;
                resetCycleState(); // faza 0 nowego generatora (centrowanie robi sama faza 0)
                p.displayClientMessage(Component.literal("[AreaDigger] Generator " + (curGen + 1)
                    + "/" + stands.size() + " - jestem na bloku " + standPos.toShortString() + ", start od fazy 0 (centrowanie)."), false);
            } else {
                phase = PH_HOME;
                homeState = 1; // dokladne ustawienie na miejscu startu + kat patrzenia
                homeThen = HOME_END;
                retX = homeX;
                retZ = homeZ;
                walkTicks = 0;
                curTarget = null;
                progressTicks = 0;
                lastKey = -1;
                tickCounter = 0;
            }
            return;
        }
        // ruch KARDYNALNY: glowa zawsze na 0/90/180/270 stopni (obrot plynny), idziemy tylko prosto w tym kierunku.
        // Najpierw krotsza os, potem dluzsza. Skaczemy na to, na co da sie wskoczyc; sciana nie do przeskoczenia =
        // skret o 90 stopni w bok i marsz wzdluz sciany, az droga w kierunku celu bedzie wolna.
        Level level = mc.level;
        Direction goal;
        if (travelXFirst) goal = Math.abs(dx) > 0.5 ? xDir(dx) : zDir(dz);
        else goal = Math.abs(dz) > 0.5 ? zDir(dz) : xDir(dx);
        boolean near = dist < 3.0; // tuz przy celu nie obchodzimy scian (cel moze stac przy wyzszych elementach)
        double spread = near ? 0.0 : 0.35;

        boolean blocked = p.onGround() && p.horizontalCollision;
        double moved = Math.abs(p.getX() - lastTx) + Math.abs(p.getZ() - lastTz);
        lastTx = p.getX();
        lastTz = p.getZ();
        if (blocked && moved < 0.01) blockedTicks++;
        else blockedTicks = 0;

        Direction moveDir = goal;
        if (detourSide != null) {
            if (goal != detourGoal || near
                || obstacleAhead(level, p, goal.getStepX(), goal.getStepZ(), 0.0, 0.9, 0.65) < 2) {
                detourSide = null; // droga w kierunku celu wolna (z zapasem) - wracamy na kurs
            } else {
                moveDir = detourSide;
                if (obstacleAhead(level, p, moveDir.getStepX(), moveDir.getStepZ(), 0.0, 0.9) == 2 || blockedTicks > 25) {
                    detourSide = detourSide.getOpposite(); // bok tez zablokowany - druga strona
                    lastSide = detourSide;
                    blockedTicks = 0;
                    if (++detourFlips > 12) {
                        travelStuck(mc, p);
                        return;
                    }
                    moveDir = detourSide;
                }
            }
        } else if (!near) {
            int aheadGoal = obstacleAhead(level, p, goal.getStepX(), goal.getStepZ(), 0.0, 0.9, spread);
            if (aheadGoal == 2 || blockedTicks > 25) {
                detourSide = pickSide(level, p, goal, dx, dz);
                detourGoal = goal;
                lastSide = detourSide;
                blockedTicks = 0;
                moveDir = detourSide;
            }
        }

        // SKRET: najpierw IDEALNE centrowanie na srodku biezacego bloku (koncowka na shifcie, az postac stanie),
        // potem plynny obrot glowy (zawsze 90/180/270 stopni), dopiero potem dalszy marsz
        if (curDir == null) { // start marszu z bloku startowego (juz wycentrowani): najpierw ustaw glowe w kierunku marszu
            curDir = moveDir;
            turnTo = moveDir;
            turnState = 2;
        }
        if (turnState == 0 && moveDir != curDir) {
            turnState = 1;
            turnTo = moveDir;
            centerTicks = 0;
            centerStable = 0;
            turnCX = Math.floor(p.getX()) + 0.5; // srodek bloku, na ktorym stoimy w chwili skretu
            turnCZ = Math.floor(p.getZ()) + 0.5;
        }
        if (turnState == 1) {
            smoothLook(p, curDir.toYRot(), 10f); // w czasie centrowania nadal patrzymy w stary kierunek
            if (centerOn(mc, p, turnCX, turnCZ) || ++centerTicks > 300) {
                turnState = 2;
                centerStable = 0;
            } else {
                return;
            }
        }
        if (turnState == 2) {
            float ty = turnTo.toYRot();
            smoothLook(p, ty, 10f);
            if (Math.abs(Mth.wrapDegrees(ty - p.getYRot())) < 3f) {
                curDir = turnTo;
                turnState = 0;
            } else {
                return; // jeszcze sie obracamy
            }
        }
        moveDir = curDir;

        int ahead = obstacleAhead(level, p, moveDir.getStepX(), moveDir.getStepZ(), 0.0, 0.9, spread);
        if (!inColumn && p.onGround() && (ahead == 1 || blocked && ahead < 2 || near && ahead > 0)) {
            mc.options.keyJump.setDown(true); // przeszkoda do przeskoczenia - skok
        }
        float yaw = moveDir.toYRot();
        smoothLook(p, yaw, 10f);
        if (!inColumn && Math.abs(Mth.wrapDegrees(yaw - p.getYRot())) < 10f) { // idziemy dopiero, gdy glowa jest juz w tym kierunku
            moveToward(mc, p, moveDir.getStepX(), moveDir.getStepZ(),
                detourSide == null && dist > 4.0 && p.getFoodData().getFoodLevel() > 6);
        }
        if (++walkTicks > 6000) travelStuck(mc, p);
    }

    private static Direction xDir(double dx) {
        return dx > 0 ? Direction.EAST : Direction.WEST;
    }

    private static Direction zDir(double dz) {
        return dz > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    /** Ile blokow w bok (po stronie side) trzeba przejsc, zeby droga w kierunku goal byla wolna (99 = brak w 12 blokach). */
    private int clearDistance(Level level, LocalPlayer p, Direction goal, Direction side) {
        int sign = side == goal.getClockWise() ? 1 : -1; // + = prawa strona wzgledem kierunku marszu
        for (int l = 1; l <= 12; l++) {
            if (obstacleAhead(level, p, goal.getStepX(), goal.getStepZ(), l * sign, 0.9, 0.65) < 2) return l;
        }
        return 99;
    }

    /** Wybiera strone obchodzenia sciany: krotsza droga bokiem; przy remisie - ta, w ktora i tak trzeba isc, potem ostatnia. */
    private Direction pickSide(Level level, LocalPlayer p, Direction goal, double dx, double dz) {
        double lateralDelta = goal.getAxis() == Direction.Axis.X ? dz : dx; // odchylenie na prostopadlej osi
        Direction pref = goal.getClockWise();
        if (Math.abs(lateralDelta) > 0.5) {
            pref = goal.getAxis() == Direction.Axis.X ? zDir(dz) : xDir(dx);
        } else if (lastSide != null && lastSide.getAxis() != goal.getAxis()) {
            pref = lastSide;
        }
        int cp = clearDistance(level, p, goal, pref);
        int co = clearDistance(level, p, goal, pref.getOpposite());
        return co < cp ? pref.getOpposite() : pref;
    }

    /**
     * Marsz sie nie udaje (np. >90 s bez postepu): w drodze do kolejnego generatora wracamy na punkt startu
     * 1. generatora zamiast wylaczac moda; jesli nie da sie dojsc nawet tam - dopiero wtedy stop.
     */
    private void travelStuck(Minecraft mc, LocalPlayer p) {
        if (travelThen == TRAVEL_NEXT_GEN) {
            p.displayClientMessage(Component.literal("[AreaDigger] Nie moge dojsc do generatora " + (curGen + 1)
                + " (brak postepu przez 90 s) - wracam na punkt startu 1. generatora."), false);
            forceVisit = false;
            setGenerator(0);
            beginTravel(homeX, homeZ, TRAVEL_HOME);
        } else {
            stop(mc, "Nie moge wrocic na punkt startu - stop.");
        }
    }

    /** Czy blok jest "przechodni" (bez kolizji: powietrze, trawa, kwiaty itp.). */
    private boolean passable(Level level, BlockPos pos) {
        var shape = level.getBlockState(pos).getCollisionShape(level, pos);
        // puste albo niskie (do pol bloku: sniegowa warstwa, dywan, dolna plyta) - postac wchodzi na to sama
        return shape.isEmpty() || shape.max(Direction.Axis.Y) <= 0.5;
    }

    /** 0 = droga wolna, 1 = przeszkoda do 1 bloku (da sie wskoczyc), 2 = sciana lub cos wyzszego niz 1 blok. */
    private int obstacleAt(Level level, double x, double y, double z) {
        BlockPos feet = BlockPos.containing(x, y + 0.05, z);
        if (!passable(level, feet.above())) return 2;
        if (passable(level, feet)) return 0;
        // wyzsze niz 1 blok (plot, murek) nie da sie wskoczyc; do skoku potrzeba tez miejsca nad przeszkoda
        double h = level.getBlockState(feet).getCollisionShape(level, feet).max(Direction.Axis.Y);
        if (h > 1.0) return 2;
        return passable(level, feet.above(2)) ? 1 : 2;
    }

    /** Najgorsza przeszkoda w kierunku (ux,uz) w odleglosci dist, sprawdzana na calej szerokosci postaci (3 punkty). */
    private int obstacleAhead(Level level, LocalPlayer p, double ux, double uz, double lateral, double dist) {
        return obstacleAhead(level, p, ux, uz, lateral, dist, 0.35);
    }

    /** spread = odleglosc bocznych punktow od srodka (0 = sprawdza tylko srodek, np. tuz przy celu). */
    private int obstacleAhead(Level level, LocalPlayer p, double ux, double uz, double lateral, double dist, double spread) {
        double lx = -uz;
        double lz = ux;
        int worst = 0;
        for (int i = -1; i <= 1; i++) {
            double off = lateral + i * spread;
            worst = Math.max(worst, obstacleAt(level, p.getX() + ux * dist + lx * off,
                p.getY(), p.getZ() + uz * dist + lz * off));
        }
        return worst;
    }

    // ------------------------------------------------------------------ faza 4 (powrot)

    /**
     * Powrot: najpierw do komorki w rogu (po wykopanym obszarze), potem dokladnie w miejsce,
     * z ktorego zaczeto (ostatnie centymetry na shifcie), na koncu plynnie przywraca spojrzenie.
     */
    private void phaseHome(Minecraft mc, LocalPlayer p) {
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Powrot na miejsce startu..."), true);
        }
        checkProgress(mc, 700000 + homeState);
        if (homeState == 1 && homeThen == HOME_NEXT) {
            // przed marszem do kolejnego generatora: IDEALNE wycentrowanie na srodku bloku startowego
            // (ostatnie centymetry na shifcie, czekamy az postac calkiem wyhamuje)
            if (centerOn(mc, p, retX, retZ)) {
                homeState = 2;
                walkTicks = 0;
                centerStable = 0;
                return;
            }
            if (++walkTicks > 1200) stop(mc, "Nie moge wycentrowac sie na bloku startowym - stop.");
            return;
        }
        if (homeState < 2) {
            double tx;
            double tz;
            double thr;
            if (homeState == 0) {
                Vec3 c = Vec3.atBottomCenterOf(start);
                tx = c.x;
                tz = c.z;
                thr = 0.25;
            } else {
                tx = retX;
                tz = retZ;
                thr = 0.06;
            }
            double dx = tx - p.getX();
            double dz = tz - p.getZ();
            double dist = Math.sqrt(dx * dx + dz * dz);
            if (dist < thr) {
                homeState++;
                walkTicks = 0;
                return;
            }
            if (!(homeState == 1 && dist < 0.6)) { // przy samym celu nie kreci juz glowa
                float heading = (float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
                smoothLook(p, heading, 10f);
            }
            if (homeState == 1 && dist < 0.6) mc.options.keyShift.setDown(true);
            moveToward(mc, p, dx, dz, homeState == 0 && dist > 3.0 && p.getFoodData().getFoodLevel() > 6);
            if (++walkTicks > 1200) stop(mc, "Nie moge wrocic na miejsce startu - stop.");
            return;
        }
        if (homeThen == HOME_NEXT) { // wycentrowani na bloku startowym - chwila na wyhamowanie i ruszamy do kolejnego generatora
            if (++walkTicks < 8) return;
            goToNextOrHome(mc, p);
            return;
        }
        smoothLook(p, homeYaw, homePitch);
        if (Math.abs(Mth.wrapDegrees(homeYaw - p.getYRot())) < 1.5f
            && Math.abs(homePitch - p.getXRot()) < 1.5f) {
            if (cfg.loop) {
                phase = PH_WAIT;
                tickCounter = 0;
                p.displayClientMessage(Component.literal("[AreaDigger] Wrocilem (cykl " + cycle
                    + " gotowy). Czekam na odnowienie obszaru."), false);
            } else {
                stop(mc, "Gotowe! Wrocilem na miejsce startu.");
            }
        }
    }

    // ------------------------------------------------------------------ faza 5 (czekanie na odnowienie)

    /** Ile % obszaru jest znow wypelnione (niepuste bloki). */
    private int filledPercent(Level level) {
        long cnt = 0;
        for (int y = 0; y < height; y++) {
            for (int a = 0; a < length; a++) {
                for (int b = 0; b < width; b++) {
                    if (!level.getBlockState(areaCell(a, b).above(y)).isAir()) cnt++;
                }
            }
        }
        return (int) (cnt * 100 / ((long) length * width * height));
    }

    private boolean regrown(Level level) {
        long total = (long) length * width * height;
        long need = Math.max(1, total * cfg.loopPercent / 100);
        long cnt = 0;
        for (int y = 0; y < height; y++) {
            for (int a = 0; a < length; a++) {
                for (int b = 0; b < width; b++) {
                    if (!level.getBlockState(areaCell(a, b).above(y)).isAir() && ++cnt >= need) return true;
                }
            }
        }
        return false;
    }

    /** Zaczyna kolejny cykl: ta sama pozycja startowa, ten sam obszar, od fazy 0. */
    private void restart() {
        cycle++;
        fallbackDone = false;
        forceVisit = false;
        resetCycleState();
    }

    /** Stoi na miejscu startu i co sekunde sprawdza, czy obszar sie odnowil (timery i jedzenie dzialaja dalej). */
    private void phaseWait(Minecraft mc, LocalPlayer p) {
        if (tickCounter % 20 != 0) return;
        if (regrown(mc.level)) {
            p.displayClientMessage(Component.literal("[AreaDigger] Obszar sie odnowil - start cyklu " + (cycle + 1) + "."), false);
            restart();
            return;
        }
        p.displayClientMessage(Component.literal("Czekam na odnowienie obszaru: " + filledPercent(mc.level)
            + "% wypelnione, wymagane " + cfg.loopPercent + "% (cykl " + cycle + " gotowy)"), true);
        if (tickCounter % 600 == 0) { // co 30 s wiadomosc na czacie, zeby bylo widac dlaczego stoi
            p.displayClientMessage(Component.literal("[AreaDigger] Nadal czekam: obszar wypelniony w "
                + filledPercent(mc.level) + "%, a start nastapi przy " + cfg.loopPercent
                + "%. Jesli to sie nie zmienia, obniz prog: /dig looppct 90"), false);
        }
    }

    // ------------------------------------------------------------------ kopanie

    /** Wybiera cel: trzyma sie jednego bloku az zniknie (zeby nie zerowac postepu lamania). */
    private BlockPos pick(Minecraft mc, LocalPlayer p, List<BlockPos> cands) {
        Vec3 eye = p.getEyePosition();
        double lim = 4.3 * 4.3;
        if (curTarget != null) {
            if (!mc.level.getBlockState(curTarget).isAir()
                && Vec3.atCenterOf(curTarget).distanceToSqr(eye) <= lim) {
                return curTarget;
            }
            curTarget = null;
        }
        BlockPos best = null;
        double bd = lim;
        for (BlockPos b : cands) {
            if (mc.level.getBlockState(b).isAir()) continue;
            double d = Vec3.atCenterOf(b).distanceToSqr(eye);
            if (d < bd) {
                bd = d;
                best = b;
            }
        }
        curTarget = best;
        return best;
    }

    // ---------------------------------------------------- ruch glowy i nog

    // stan "ludzkiego" obrotu: przy duzych obrotach glowa lekko zbacza w gore/dol i wraca
    private float turnTarget, turnTotal, turnAmp, turnAmp2;

    /**
     * Plynny obrot glowy w strone zadanego yaw/pitch (z lekka zmienna predkoscia).
     * Przy duzych obrotach (>= 25 stopni) pitch dostaje dodatkowe, losowe wychylenie w gore/dol
     * (kilka stopni), ktore rosnie w trakcie obrotu i wygasa do zera tuz przed jego koncem -
     * dzieki temu na koncu obrotu pitch jest dokladnie taki, jak bez wychylenia. Tempo obrotu
     * sie nie zmienia (wychylenie dotyczy tylko pitch), wiec kopanie nie zwalnia.
     */
    private void smoothLook(LocalPlayer p, float targetYaw, float targetPitch) {
        float dy = Mth.wrapDegrees(targetYaw - p.getYRot());
        float ady = Math.abs(dy);
        float adj = 0f;
        if (ady < 1.5f) {
            turnTotal = 0f; // obrot skonczony
        } else {
            if (turnTotal == 0f || Math.abs(Mth.wrapDegrees(targetYaw - turnTarget)) > 3f) {
                turnTarget = targetYaw; // nowy obrot
                turnTotal = ady;
                if (ady >= 25f) {
                    turnAmp = (2f + rnd.nextFloat() * 3.5f) * (rnd.nextBoolean() ? 1f : -1f);
                    turnAmp2 = (rnd.nextFloat() - 0.5f) * 2f;
                } else {
                    turnAmp = 0f;
                    turnAmp2 = 0f;
                }
            }
            if (turnTotal >= 25f) {
                float prog = Mth.clamp(1f - ady / turnTotal, 0f, 1f);
                adj = turnAmp * (float) Math.sin(Math.PI * prog)
                    + turnAmp2 * (float) Math.sin(2.0 * Math.PI * prog);
            }
        }
        float dp = targetPitch + adj - p.getXRot();
        p.setYRot(p.getYRot() + ease(dy));
        p.setXRot(Mth.clamp(p.getXRot() + ease(dp), -90f, 90f));
    }

    private float ease(float d) {
        float a = Math.abs(d);
        if (a < 0.4f) return d;
        float step = (a * 0.22f + 0.6f) * (0.85f + rnd.nextFloat() * 0.3f);
        return Math.copySign(Math.min(step, Math.min(a, 14f)), d);
    }

    /**
     * Dokladne wycentrowanie na punkcie (cx, cz): jedzie z uwzglednieniem poslizgu (przewidywany punkt zatrzymania),
     * ostatnie ~0.7 bloku na shifcie, i zwraca true dopiero gdy postac stoi na ziemi, jest ~5 cm od srodka
     * i jest praktycznie nieruchoma przez 3 kolejne ticki (shift caly czas wcisniety).
     */
    private boolean centerOn(Minecraft mc, LocalPlayer p, double cx, double cz) {
        double dx = cx - p.getX();
        double dz = cz - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        Vec3 v = p.getDeltaMovement();
        double speed = Math.sqrt(v.x * v.x + v.z * v.z);
        if (dist < 0.7) mc.options.keyShift.setDown(true);
        if (p.onGround() && dist < 0.05 && speed < 0.01) {
            return ++centerStable >= 3;
        }
        centerStable = 0;
        // tyle jeszcze przejedzie sam po puszczeniu klawisza (deltaMovement jest juz po tarciu: ~2.2 x)
        double px = dx - v.x * 2.2;
        double pz = dz - v.z * 2.2;
        if (Math.sqrt(px * px + pz * pz) > 0.04) moveToward(mc, p, px, pz, false);
        return false;
    }

    /** Naciska klawisze tak, zeby isc w kierunku (dx,dz) niezaleznie od tego, gdzie patrzy glowa. */
    private void moveToward(Minecraft mc, LocalPlayer p, double dx, double dz, boolean sprint) {
        double heading = Mth.atan2(dz, dx) * 180.0 / Math.PI - 90.0;
        double rel = Mth.wrapDegrees(heading - p.getYRot()) * Math.PI / 180.0;
        double f = Math.cos(rel);
        double sd = Math.sin(rel);
        boolean fw = f > 0.38;
        mc.options.keyUp.setDown(fw);
        mc.options.keyDown.setDown(f < -0.38);
        mc.options.keyRight.setDown(sd > 0.38);
        mc.options.keyLeft.setDown(sd < -0.38);
        if (sprint && fw) mc.options.keySprint.setDown(true);
    }

    /** Kopie jeden blok: najpierw plynnie obraca glowe w jego strone, kopie dopiero gdy celuje. */
    private void mine(Minecraft mc, LocalPlayer p, BlockPos pos, boolean lookUp) {
        Level level = mc.level;
        BlockState st = level.getBlockState(pos);
        if (st.isAir()) return;

        if (st.getDestroySpeed(level, pos) < 0f) {
            stop(mc, "Niezniszczalny blok przy " + pos.toShortString() + " - stop.");
            return;
        }
        if (!safe(level, pos)) {
            stop(mc, "Woda lub lawa przy " + pos.toShortString() + " - stop.");
            return;
        }
        if (!selectTool(mc, p, st)) return;

        Vec3 eye = p.getEyePosition();
        Vec3 c = Vec3.atCenterOf(pos);
        double dx = c.x - eye.x, dy = c.y - eye.y, dz = c.z - eye.z;
        if (dx * dx + dy * dy + dz * dz > 4.5 * 4.5) return;

        double hdist = Math.sqrt(dx * dx + dz * dz);
        if (lookUp) {
            if (p.getXRot() > -75f) return; // jeszcze nie patrzymy w gore (glowa obracana w phase2)
        } else {
            float wantPitch = (float) -(Mth.atan2(dy, hdist) * 180.0 / Math.PI);
            if (yawLocked) {
                // fazy 0 i 1: kierunek patrzenia zablokowany (lookYaw), rusza sie tylko pitch
                smoothLook(p, lookYaw, wantPitch);
                if (Math.abs(Mth.wrapDegrees(lookYaw - p.getYRot())) > 5f
                    || Math.abs(wantPitch - p.getXRot()) > 12f) {
                    return;
                }
            } else {
                float wantYaw = hdist < 0.35 ? p.getYRot() : (float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
                smoothLook(p, wantYaw, wantPitch);
                if (Math.abs(Mth.wrapDegrees(wantYaw - p.getYRot())) > 12f
                    || Math.abs(wantPitch - p.getXRot()) > 12f) {
                    return; // glowa jeszcze sie obraca
                }
            }
        }

        // Kopiemy WYLACZNIE blok, na ktory faktycznie wskazuje celownik (promien z oczu gracza wzdluz
        // aktualnego kierunku patrzenia) - nie ten, ktory "chcielibysmy" kopac.
        // Promien liczymy z rotacji, ktora serwer/antycheat faktycznie widzi (sprzed obrotu w tym ticku),
        // zeby blok pod celownikiem u nas = blok pod celownikiem u niego.
        float pr = sentPitch * ((float) Math.PI / 180F);
        float yr = -sentYaw * ((float) Math.PI / 180F);
        Vec3 look = new Vec3(Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        Vec3 reachEnd = eye.add(look.x * 4.5, look.y * 4.5, look.z * 4.5);
        BlockHitResult hit = level.clip(new ClipContext(eye, reachEnd,
            ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        if (hit == null || hit.getType() != HitResult.Type.BLOCK) return; // celownik nie trafia w zaden blok
        BlockPos hp = hit.getBlockPos();
        if (!inArea(hp)) return; // celownik na bloku spoza kopanego obszaru - nie ruszamy
        if (!hp.equals(pos)) {
            BlockState hst = level.getBlockState(hp);
            if (hst.isAir()) return;
            if (hst.getDestroySpeed(level, hp) < 0f) {
                stop(mc, "Niezniszczalny blok przy " + hp.toShortString() + " - stop.");
                return;
            }
            if (!safe(level, hp)) {
                stop(mc, "Woda lub lawa przy " + hp.toShortString() + " - stop.");
                return;
            }
            if (!selectTool(mc, p, hst)) return;
        }

        mc.gameMode.continueDestroyBlock(hp, hit.getDirection());
        p.swing(InteractionHand.MAIN_HAND);
    }

    /**
     * Idzie bokiem (os "w prawo") tak, zeby zatrzymac sie na srodku komorki o wspolrzednej targetT.
     * Jedzie pelnym tempem, a ostatnie ~0.6 bloku na shifcie; odpuszcza klawisz z wyprzedzeniem
     * (uwzglednia poslizg postaci) i w razie potrzeby delikatnie koryguje. Zwraca true, gdy stoi na srodku.
     */
    private boolean approachT(Minecraft mc, LocalPlayer p, double targetT) {
        double t = tCoord(p);
        Vec3 dm = p.getDeltaMovement();
        double v = dm.x * right.getStepX() + dm.z * right.getStepZ();
        double e = targetT - t;
        if (Math.abs(e) < 0.6) mc.options.keyShift.setDown(true); // ostatnie ~0.6 bloku na shifcie - dokladne wycentrowanie
        if (Math.abs(e) < 0.04 && Math.abs(v) < 0.01) return true;
        if (Math.abs(e) < 0.3 && ++settleTicks > 80 && Math.abs(e) < 0.15) return true; // zabezpieczenie
        double predictedStop = t + v * 2.2; // tyle jeszcze przejedzie sam po puszczeniu klawisza
        double pe = targetT - predictedStop;
        double lateral = pe > 0.03 ? 1.0 : (pe < -0.03 ? -1.0 : 0.0);
        double corr = Mth.clamp(-(sCoord(p) - rowA) * 3.0, -0.6, 0.6); // lekka korekta dryfu przod/tyl
        if (lateral != 0.0) {
            moveToward(mc, p, right.getStepX() * lateral + fwd.getStepX() * corr,
                right.getStepZ() * lateral + fwd.getStepZ() * corr, false);
        } else if (Math.abs(corr) > 0.4) {
            moveToward(mc, p, fwd.getStepX() * corr, fwd.getStepZ() * corr, false);
        }
        return false;
    }

    /** Kopie to, na co wskazuje celownik (rotacja bez zmian), jesli to blok z obszaru. Nie uzywa klawisza myszy. */
    private void digCrosshair(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        Vec3 eye = p.getEyePosition();
        float pr = sentPitch * ((float) Math.PI / 180F);
        float yr = -sentYaw * ((float) Math.PI / 180F);
        Vec3 look = new Vec3(Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        Vec3 end = eye.add(look.x * 4.5, look.y * 4.5, look.z * 4.5);
        BlockHitResult hit = level.clip(new ClipContext(eye, end,
            ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        if (hit == null || hit.getType() != HitResult.Type.BLOCK) return;
        BlockPos hp = hit.getBlockPos();
        if (!inArea(hp)) return;
        BlockState hs = level.getBlockState(hp);
        if (hs.isAir()) return;
        if (hs.getDestroySpeed(level, hp) < 0f) {
            stop(mc, "Niezniszczalny blok przy " + hp.toShortString() + " - stop.");
            return;
        }
        if (!safe(level, hp)) {
            stop(mc, "Woda lub lawa przy " + hp.toShortString() + " - stop.");
            return;
        }
        if (!selectTool(mc, p, hs)) return;
        mc.gameMode.continueDestroyBlock(hp, hit.getDirection());
        p.swing(InteractionHand.MAIN_HAND);
    }

    /** Czy pod celownikiem (zasieg 4.5) jest jeszcze niepusty blok z kopanego obszaru. */
    private boolean crosshairOnBlock(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        Vec3 eye = p.getEyePosition();
        float pr = sentPitch * ((float) Math.PI / 180F);
        float yr = -sentYaw * ((float) Math.PI / 180F);
        Vec3 look = new Vec3(Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        Vec3 end = eye.add(look.x * 4.5, look.y * 4.5, look.z * 4.5);
        BlockHitResult hit = level.clip(new ClipContext(eye, end,
            ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
        return hit != null && hit.getType() == HitResult.Type.BLOCK && inArea(hit.getBlockPos())
            && !level.getBlockState(hit.getBlockPos()).isAir();
    }

    /** Czy blok nalezy do kopanego prostopadloscianu. */
    private boolean inArea(BlockPos b) {
        int dx = b.getX() - start.getX();
        int dz = b.getZ() - start.getZ();
        int a = dx * fwd.getStepX() + dz * fwd.getStepZ();
        int c = dx * right.getStepX() + dz * right.getStepZ();
        int y = b.getY() - start.getY();
        return a >= 0 && a < length && c >= 0 && c < width && y >= 0 && y < height;
    }

    /** Brak wody/lawy w kopanym bloku i jego 6 sasiadach. */
    private boolean safe(Level level, BlockPos pos) {
        if (!level.getFluidState(pos).isEmpty()) return false;
        for (Direction d : Direction.values()) {
            if (!level.getFluidState(pos.relative(d)).isEmpty()) return false;
        }
        return true;
    }

    // ------------------------------------------------------------ narzedzia

    private static boolean usable(ItemStack s) {
        return !s.isDamageableItem() || s.getMaxDamage() - s.getDamageValue() > 2;
    }

    private static int percent(ItemStack s) {
        if (!s.isDamageableItem()) return 100;
        return (s.getMaxDamage() - s.getDamageValue()) * 100 / Math.max(1, s.getMaxDamage());
    }

    /** Wybiera najlepsze narzedzie z hotbara. false = nie mozna kopac w tej chwili. */
    private boolean selectTool(Minecraft mc, LocalPlayer p, BlockState st) {
        Inventory inv = p.getInventory();
        int cur = inv.getSelectedSlot();
        ItemStack cs = inv.getItem(cur);
        int best = cur;
        float bestSp = cs.getDestroySpeed(st);

        for (int i = 0; i < 9; i++) {
            if (i == cur) continue;
            ItemStack s = inv.getItem(i);
            if (!usable(s)) continue;
            float sp = s.getDestroySpeed(st);
            if (sp > bestSp + 0.01f) {
                best = i;
                bestSp = sp;
            }
        }

        // Auto Replace: aktualne narzedzie ma malo wytrzymalosci -> wez rownie dobre, ale swiezsze
        if (cfg.autoReplace && best == cur && percent(cs) < cfg.repairPercent) {
            int bestPct = percent(cs) + 10;
            for (int i = 0; i < 9; i++) {
                if (i == cur) continue;
                ItemStack s = inv.getItem(i);
                if (!usable(s)) continue;
                if (s.getDestroySpeed(st) >= bestSp - 0.01f && percent(s) > bestPct) {
                    best = i;
                    bestPct = percent(s);
                }
            }
        }

        if (best != cur) {
            inv.setSelectedSlot(best);
            cs = inv.getItem(best);
        }

        if (!usable(cs)) {
            if (cfg.autoRepair) { // czekamy na naprawe
                if (tickCounter % 40 == 0) {
                    p.displayClientMessage(Component.literal("Narzedzie prawie zepsute - czekam na naprawe ("
                        + cfg.repairCommand + ")"), true);
                }
                return false;
            }
            stop(mc, "Narzedzie prawie zepsute - stop (wlacz /dig repair true lub wymien kilof).");
            return false;
        }
        return true;
    }

    private void handleRepair(LocalPlayer p) {
        if (!cfg.autoRepair) return;
        long now = System.currentTimeMillis();
        long since = now - lastRepair;
        boolean timeUp = since >= cfg.repairMinutes * 60_000L;
        // awaryjnie: trzymane narzedzie prawie zepsute (min. 10 s od ostatniej naprawy)
        Inventory inv = p.getInventory();
        ItemStack s = inv.getItem(inv.getSelectedSlot());
        boolean broken = s.isDamageableItem() && !usable(s) && since >= 10_000L;
        if (timeUp || broken) {
            send(p, cfg.repairCommand);
            lastRepair = now;
        }
    }

    // ----------------------------------------------------------------- jedzenie

    private boolean handleEat(Minecraft mc, LocalPlayer p) {
        if (eatCooldown > 0) eatCooldown--;

        if (eatState == 0) {
            if (!cfg.autoEat || eatCooldown > 0 || p.getFoodData().getFoodLevel() > cfg.eatBelow) return false;
            int slot = findFood(p);
            if (slot < 0) {
                if (!noFoodWarned) {
                    noFoodWarned = true;
                    p.displayClientMessage(Component.literal("[AreaDigger] Brak jedzenia na hotbarze!"), false);
                }
                return false;
            }
            noFoodWarned = false;
            prevSlot = p.getInventory().getSelectedSlot();
            p.getInventory().setSelectedSlot(slot);
            mc.options.keyUse.setDown(true);
            eatState = 1;
            eatTicks = 0;
            curTarget = null;
            return true;
        }

        eatTicks++;
        if (p.isUsingItem()) eatState = 2;
        boolean done = (eatState == 2 && !p.isUsingItem())
            || (eatState == 1 && eatTicks > 15)
            || eatTicks > 100;
        if (done) {
            mc.options.keyUse.setDown(false);
            p.getInventory().setSelectedSlot(prevSlot);
            eatState = 0;
            eatCooldown = 40;
        }
        return true;
    }

    private int findFood(LocalPlayer p) {
        Inventory inv = p.getInventory();
        for (int i = 0; i < 9; i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty() || !s.has(DataComponents.FOOD)) continue;
            if (s.is(Items.ROTTEN_FLESH) || s.is(Items.SPIDER_EYE) || s.is(Items.POISONOUS_POTATO)
                || s.is(Items.PUFFERFISH) || s.is(Items.CHORUS_FRUIT)
                || s.is(Items.GOLDEN_APPLE) || s.is(Items.ENCHANTED_GOLDEN_APPLE)) continue;
            return i;
        }
        return -1;
    }

    // -------------------------------------------------------------------- timery

    private void runTimers(LocalPlayer p) {
        long now = System.currentTimeMillis();
        for (int i = 0; i < 3; i++) {
            String cmd = cfg.timerCommands[i];
            int min = cfg.timerMinutes[i];
            if (cmd == null || cmd.isBlank() || min <= 0) continue;
            if (now - lastTimer[i] >= min * 60_000L) {
                send(p, cmd);
                lastTimer[i] = now;
            }
        }
    }

    private void send(LocalPlayer p, String cmd) {
        String c = cmd.trim();
        if (c.startsWith("/")) c = c.substring(1);
        if (!c.isEmpty()) p.connection.sendCommand(c);
    }
}
