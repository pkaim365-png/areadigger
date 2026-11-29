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
 * Ustawienie: stan JEDEN BLOK PRZED lewym rogiem obszaru, twarza w kierunku kopania.
 *
 * Fazy:
 *  0 WEJSCIE        - wykopuje komorke w rogu, wchodzi do niej, plynnie obraca glowe w prawo i kopie pasek 1x2
 *                     wzdluz przedniej krawedzi (rzad 0) na cala szerokosc.
 *  1 DOLNE WARSTWY  - (glowa i nogi) dla kazdego rzedu "stanowiska": wycentrowanie na srodku bloku w prawym rogu
 *                     i patrzenie idealnie przed siebie -> przejscie w LEWO (kopie blok pod celownikiem, bez
 *                     zatrzymywania) -> na lewym koncu obrot na kat (yaw +0.1 / pitch 23.9) -> przejscie w PRAWO ->
 *                     marsz 4 bloki do przodu (na 4. bloku znowu centrowanie + patrzenie prosto) -> to samo od nowa.
 *                     Stanowiska: 0, 4, 8, ... a ostatnie ograniczone do konca obszaru (np. dlugosc 13: 0, 4, 8).
 *                     Gdy na poziomie glowy i nog nie ma juz zadnych blokow w calym obszarze -> faza 2.
 *  2 DALEKI ROG     - idzie do dalekiego prawego rogu obszaru, centruje sie na srodku bloku i patrzy idealnie w gore.
 *  3 GORNE WARSTWY  - glowa zablokowana prosto w gore, postac chodzi wezykiem po wykopanej podlodze (bez zatrzymywania)
 *                     i kopie tylko bloki bezposrednio nad soba.
 *  4 SPRZATANIE     - kontrola: jesli gdziekolwiek w obszarze zostal blok (np. spadl zwir), idzie i go kopie.
 *  5 POWROT         - wraca w miejsce, z ktorego zaczela.
 *  6 CZEKANIE       - (petla) czeka az obszar sie odnowi i zaczyna od fazy 0.
 */
public class Digger {
    /** Kat patrzenia podczas przejscia w prawo (z F3): yaw wzgledem kierunku kopania i pitch (w dol = plus). */
    private static final float BACK_YAW_OFFSET = 0.1f;
    private static final float BACK_PITCH = 23.9f;
    /** O ile rzedow do przodu przesuwa sie stanowisko po kazdej parze przejsc (lewo + prawo). */
    private static final int ADVANCE_BLOCKS = 4;
    /** Ile razy powtorzyc pare przejsc na tym samym stanowisku, gdy po niej nadal sa bloki w zasiegu. */
    private static final int MAX_REPEATS = 2;
    /** Max ticków (20 = 1 s) dokopywania bloku pod celownikiem na koncu przejscia, zanim mod ruszy dalej. */
    private static final int FINISH_TICKS = 60;
    /** Stala pauza na prawym koncu przejscia (20 ticków = 1 s): stoi nieruchomo i kopie, zeby ostatni blok na pewno znikl. */
    private static final int RIGHT_END_WAIT_TICKS = 18;
    /** Max ticków (20 = 1 s) na dokopanie resztki bloku w prawym rogu przed marszem do przodu. */
    private static final int CLEAN_TICKS = 100;

    private static final int PH_ENTRY = 0, PH_SWEEP = 1, PH_CORNER = 2, PH_UPPER = 3,
        PH_CLEAN = 4, PH_HOME = 5, PH_WAIT = 6;
    private static final String[] PH_NAMES = {
        "wejscie", "dolne warstwy", "dojscie do rogu", "gorne warstwy", "sprzatanie", "powrot", "czekanie na odnowienie"
    };

    private final Config cfg;
    private final java.util.Random rnd = new java.util.Random();

    private boolean active;
    private BlockPos start;
    private Direction fwd, right;
    private float fwdYaw;
    private int length, width, height;
    private int phase;
    private int preState;           // krok fazy 0 (wejscie)
    private int sweepState;         // krok fazy 1: 0 centrowanie, 1 w lewo, 2 obrot na kat, 3 w prawo, 4 marsz do przodu
    private int cornerState;        // krok fazy 2: 0 marsz do rogu i centrowanie, 1 obrot glowy w gore
    private int rowA;               // rzad (0 = przednia krawedz), na ktorym stoi postac w fazie 1
    private int advanceTo;          // rzad, do ktorego idziemy w kroku 4 fazy 1
    private int cleanTicks;         // ile ticków dokopuje resztke bloku w prawym rogu
    private int finishTicks;        // ile ticków dokancza blok pod celownikiem na koncu przejscia
    private int sweepRepeat;        // ile razy powtorzono pare przejsc na tym rzedzie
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
        if (phase == PH_ENTRY) detail = ", krok " + (preState + 1) + "/4";
        else if (phase == PH_SWEEP) detail = ", rzad " + rowA + "/" + (length - 1) + ", krok " + (sweepState + 1) + "/5";
        else if (phase == PH_UPPER && wps != null) detail = ", punkt " + wpIdx + "/" + wps.length;
        else if (phase == PH_WAIT) detail = " (cykl " + cycle + ")";
        return "Aktywny: " + length + "x" + width + "x" + height + ", faza " + phase + " (" + PH_NAMES[phase] + ")" + detail;
    }

    public void begin(LocalPlayer p, int l, int w, int h) {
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
        // stoisz JEDEN BLOK PRZED lewym rogiem; komorka startowa obszaru = ta przed Toba
        start = p.blockPosition().relative(fwd, 1);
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

    /** Zerowanie stanu na poczatek cyklu (start i kazdy restart petli). */
    private void resetCycleState() {
        phase = PH_ENTRY;
        preState = 0;
        sweepState = 0;
        cornerState = 0;
        rowA = 0;
        advanceTo = 0;
        sweepRepeat = 0;
        finishTicks = 0;
        cleanTicks = 0;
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
            case PH_SWEEP -> phaseSweep(mc, p);
            case PH_CORNER -> phaseCorner(mc, p);
            case PH_UPPER -> phaseUpper(mc, p);
            case PH_CLEAN -> phaseCleanup(mc, p);
            case PH_HOME -> phaseHome(mc, p);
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

    // ------------------------------------------------------------------ faza 0 (wejscie)

    /**
     * Wejscie: 0) kopie komorke w rogu (2 wysokosci), 1) wchodzi do niej,
     * 2) plynnie obraca glowe o 90 stopni w prawo, 3) kopie pasek 1x2 wzdluz przedniej krawedzi
     * na cala szerokosc i dochodzi do prawego konca -> faza 1.
     */
    private void phaseEntry(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        int lowLayers = Math.min(2, height);
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 0 (wejscie): krok " + (preState + 1) + "/4"), true);
        }
        switch (preState) {
            case 0: {
                lookYaw = fwdYaw;
                List<BlockPos> cands = new ArrayList<>();
                for (int y = 0; y < lowLayers; y++) cands.add(start.above(y));
                if (allAir(level, cands)) {
                    preState = 1;
                    curTarget = null;
                    return;
                }
                BlockPos fl = start.below();
                if (level.getBlockState(fl).isAir() || !level.getFluidState(fl).isEmpty()) {
                    stop(mc, "Brak stalej podlogi pod komorka startowa - stop.");
                    return;
                }
                checkProgress(mc, 500000);
                BlockPos target = pick(mc, p, cands);
                if (target != null) mine(mc, p, target, false);
                else smoothLook(p, fwdYaw, 10f);
                return;
            }
            case 1: {
                lookYaw = fwdYaw;
                Vec3 c = Vec3.atBottomCenterOf(start);
                double dx = c.x - p.getX();
                double dz = c.z - p.getZ();
                if (Math.sqrt(dx * dx + dz * dz) < 0.25) { // dokladne wycentrowanie robi krok 4
                    preState = 2;
                    return;
                }
                checkProgress(mc, 501000);
                smoothLook(p, fwdYaw, 10f);
                moveToward(mc, p, dx, dz, false); // wchodzimy normalnie, bez shifta
                return;
            }
            case 2: {
                lookYaw = rightYaw();
                checkProgress(mc, 502000);
                smoothLook(p, lookYaw, 12f);
                if (Math.abs(Mth.wrapDegrees(lookYaw - p.getYRot())) < 3f) preState = 3;
                return;
            }
            case 3: {
                lookYaw = rightYaw();
                int bt = -1;
                for (int b = 0; b < width && bt < 0; b++) {
                    for (int y = 0; y < lowLayers; y++) {
                        if (!level.getBlockState(areaCell(0, b).above(y)).isAir()) {
                            bt = b;
                            break;
                        }
                    }
                }
                double t = tCoord(p);
                if (bt < 0) {
                    if (t < width - 1 - 0.15) { // pasek wykopany - dojdz do prawego konca
                        smoothLook(p, lookYaw, 10f);
                        moveToward(mc, p, right.getStepX(), right.getStepZ(), false);
                        checkProgress(mc, 503999);
                        return;
                    }
                    startSweep(p); // pasek gotowy, stoimy na prawym koncu -> faza 1
                    return;
                }
                checkProgress(mc, 503000 + bt);
                BlockPos fl = areaCell(0, bt).below();
                if (level.getBlockState(fl).isAir() || !level.getFluidState(fl).isEmpty()) {
                    stop(mc, "Brak stalej podlogi pod " + areaCell(0, bt).toShortString() + " - stop.");
                    return;
                }
                List<BlockPos> cands = new ArrayList<>();
                for (int b = bt; b < Math.min(width, bt + 3); b++) {
                    for (int y = 0; y < lowLayers; y++) cands.add(areaCell(0, b).above(y));
                }
                BlockPos target = pick(mc, p, cands);
                double goal = Math.max(0, bt - 1); // stoimy w komorce przed pierwszym niewykopanym blokiem
                if (t < goal - 0.05) moveToward(mc, p, right.getStepX(), right.getStepZ(), false);
                if (target != null) mine(mc, p, target, false);
                else smoothLook(p, lookYaw, 10f);
                return;
            }
            default: {
                startSweep(p);
            }
        }
    }

    // ------------------------------------------------------------------ faza 1 (dolne warstwy)

    private void startSweep(LocalPlayer p) {
        phase = PH_SWEEP;
        sweepState = 0;
        rowA = 0;
        advanceTo = 0;
        sweepRepeat = 0;
        passes = 0;
        curTarget = null;
        tickCounter = 0;
        walkTicks = 0;
        settleTicks = 0;
        stuckTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        p.displayClientMessage(Component.literal("[AreaDigger] Wejscie gotowe - faza 1: dolne warstwy."), false);
    }

    /** Przechodzi do nastepnego kroku fazy 1 i zeruje liczniki. */
    private void sweepNext(int state) {
        sweepState = state;
        walkTicks = 0;
        settleTicks = 0;
        finishTicks = 0;
        cleanTicks = 0;
        progressTicks = 0;
        lastKey = -1;
    }

    /**
     * Faza 1, kroki: 0 wycentrowanie na srodku bloku w prawym rogu + patrzenie idealnie przed siebie,
     * 1 przejscie w lewo (kopie blok pod celownikiem), 2 obrot na kat, 3 przejscie w prawo,
     * 4 marsz o ADVANCE_BLOCKS rzedow do przodu (potem znowu krok 0 na nowym rzedzie).
     */
    private void phaseSweep(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        if (tickCounter % 20 == 0 && sweepState != 1 && sweepState != 3) {
            p.displayClientMessage(Component.literal("Faza 1: rzad " + rowA + "/" + (length - 1)
                + ", krok " + (sweepState + 1) + "/5"), true);
        }
        switch (sweepState) {
            case 0: {
                // idealnie na srodek komorki w prawym rogu (rzad rowA) i spojrzenie idealnie do przodu
                lookYaw = fwdYaw;
                checkProgress(mc, 510000 + rowA);
                Vec3 c = Vec3.atBottomCenterOf(areaCell(rowA, width - 1));
                double dx = c.x - p.getX();
                double dz = c.z - p.getZ();
                double dist = Math.sqrt(dx * dx + dz * dz);
                smoothLook(p, fwdYaw, 0f);
                if (dist >= 0.05) {
                    if (dist < 0.6) mc.options.keyShift.setDown(true); // ostatnie centymetry na shifcie
                    moveToward(mc, p, dx, dz, false);
                    if (++walkTicks > 1200) stop(mc, "Nie moge wycentrowac sie w prawym rogu - stop.");
                    return;
                }
                float dyaw = Mth.wrapDegrees(fwdYaw - p.getYRot());
                if (Math.abs(dyaw) < 0.6f && Math.abs(p.getXRot()) < 0.6f) {
                    p.setYRot(p.getYRot() + dyaw); // dokladnie do przodu
                    p.setXRot(0f);                 // dokladnie poziomo
                    sweepNext(1);
                }
                return;
            }
            case 1: {
                // glowa nieruchoma (idealnie do przodu), idzie w lewo bez zatrzymywania do konca obszaru
                // i caly czas kopie blok pod celownikiem (bez klawisza myszy - dziala tez w tle)
                lookYaw = fwdYaw;
                double t = tCoord(p);
                checkProgress(mc, 511000 + rowA * 100 + (int) Math.floor(t));
                if (tickCounter % 20 == 0) {
                    p.displayClientMessage(Component.literal("Rzad " + rowA + ": w lewo, kolumna "
                        + (int) Math.floor(t + 0.5) + " -> 0"), true);
                }
                digCrosshair(mc, p);
                if (!active) return; // digCrosshair moglo zatrzymac moda
                if (approachT(mc, p, 0.0)) { // zatrzymanie dokladnie na srodku ostatniego bloku po lewej
                    if (finishTicks < FINISH_TICKS && crosshairOnBlock(mc, p)) { // dokop to, co jeszcze pod celownikiem
                        finishTicks++;
                        return;
                    }
                    passes++;
                    if (lowerLayersClear(level)) {
                        startCorner(mc, p);
                        return;
                    }
                    sweepNext(2);
                    return;
                }
                if (++walkTicks > 800) stop(mc, "Utknal podczas przejscia w lewo - stop.");
                return;
            }
            case 2: {
                // na lewym koncu: plynnie ustawia kat patrzenia (yaw 0.1 / pitch 23.9 wzgledem kierunku kopania)
                float wantYaw = fwdYaw + BACK_YAW_OFFSET;
                lookYaw = wantYaw;
                checkProgress(mc, 512000 + rowA);
                smoothLook(p, wantYaw, BACK_PITCH);
                float dyaw = Mth.wrapDegrees(wantYaw - p.getYRot());
                if (Math.abs(dyaw) < 0.3f && Math.abs(BACK_PITCH - p.getXRot()) < 0.3f) {
                    p.setYRot(p.getYRot() + dyaw); // dokladnie zadany kat
                    p.setXRot(BACK_PITCH);
                    sweepNext(3);
                }
                return;
            }
            case 3: {
                // kat nieruchomy, idzie w prawo bez zatrzymywania do konca obszaru i caly czas kopie blok pod celownikiem
                lookYaw = fwdYaw + BACK_YAW_OFFSET;
                double t = tCoord(p);
                int tgt = width - 1;
                checkProgress(mc, 513000 + rowA * 100 + (int) Math.floor(t));
                if (tickCounter % 20 == 0) {
                    p.displayClientMessage(Component.literal("Rzad " + rowA + ": w prawo, kolumna "
                        + (int) Math.floor(t + 0.5) + " -> " + tgt), true);
                }
                digCrosshair(mc, p);
                if (!active) return;
                if (!approachT(mc, p, tgt)) {
                    if (++walkTicks > 800) stop(mc, "Utknal podczas przejscia w prawo - stop.");
                    return;
                }
                // na samym koncu stoi nieruchomo i dokopuje to, co jeszcze jest pod celownikiem (digCrosshair
                // zostalo wywolane wyzej w tym ticku) - dzieki temu ostatni blok w prawym rogu nie zostaje
                if (finishTicks < RIGHT_END_WAIT_TICKS
                    || (finishTicks < FINISH_TICKS && crosshairOnBlock(mc, p))) {
                    // stoi dalej pod katem 0.1 / 23.9 (glowa jeszcze NIE jest prostowana - to robi dopiero krok 0)
                    float wy = fwdYaw + BACK_YAW_OFFSET;
                    p.setYRot(p.getYRot() + Mth.wrapDegrees(wy - p.getYRot()));
                    p.setXRot(BACK_PITCH);
                    p.displayClientMessage(Component.literal("Prawy koniec: kopie pod katem " + BACK_YAW_OFFSET
                        + " / " + BACK_PITCH + " (" + finishTicks + "/" + RIGHT_END_WAIT_TICKS + ")"), true);
                    finishTicks++;
                    return;
                }
                // jesli w prawym rogu (ostatnie kolumny, nogi/glowa, najblizsze rzedy) dalej cos stoi - kopie to
                // celowo, obracajac glowe w strone bloku (kat patrzenia wraca przy marszu / w kroku 0)
                BlockPos leftover = leftoverNearRightEnd(level, p);
                if (leftover != null && cleanTicks < CLEAN_TICKS) {
                    cleanTicks++;
                    p.displayClientMessage(Component.literal("Prawy koniec: dokopuje resztke przy "
                        + leftover.toShortString()), true);
                    mine(mc, p, leftover, false);
                    return;
                }
                // koniec pary przejsc (lewo + prawo) na tym rzedzie
                passes++;
                if (lowerLayersClear(level)) {
                    startCorner(mc, p);
                    return;
                }
                if (blocksInFront(level, p) > 0 && sweepRepeat < MAX_REPEATS) {
                    sweepRepeat++; // cos jeszcze zostalo w zasiegu - jeszcze raz lewo/prawo na tym samym rzedzie
                    p.displayClientMessage(Component.literal("[AreaDigger] Rzad " + rowA
                        + ": w zasiegu nadal sa bloki - powtarzam lewo/prawo (" + sweepRepeat + "/" + MAX_REPEATS + ")."), false);
                    sweepNext(0);
                    return;
                }
                sweepRepeat = 0;
                if (rowA >= length - 1) { // to byl ostatni rzad - reszte (jesli cos zostalo) zbierze sprzatanie
                    startCorner(mc, p);
                    return;
                }
                advanceTo = Math.min(rowA + ADVANCE_BLOCKS, length - 1);
                sweepNext(4);
                return;
            }
            default: {
                // marsz do przodu: idzie do rzedu advanceTo; jesli w komorce tuz przed nim stoi blok (nogi/glowa),
                // zatrzymuje sie i go wykopuje (obracajac glowe w jego strone), a dopiero potem idzie dalej
                lookYaw = fwdYaw + BACK_YAW_OFFSET;
                double s = sCoord(p);
                double t = tCoord(p);
                checkProgress(mc, 514000 + advanceTo * 10 + (int) Math.floor(s * 2));
                if (tickCounter % 20 == 0) {
                    p.displayClientMessage(Component.literal("Marsz do przodu: rzad " + rowA + " -> " + advanceTo
                        + " (jestem na " + String.format("%.1f", s) + ")"), true);
                }
                if (s >= advanceTo - 0.45) { // prawie na miejscu - dokladne wycentrowanie robi krok 0
                    rowA = advanceTo;
                    sweepNext(0);
                    return;
                }
                int curA = (int) Math.floor(s + 0.5);
                int curB = Mth.clamp((int) Math.floor(t + 0.5), 0, width - 1);
                BlockPos blocker = null;
                if (curA + 1 < length) {
                    int low = Math.min(2, height);
                    for (int y = 0; y < low && blocker == null; y++) {
                        BlockPos bp = areaCell(curA + 1, curB).above(y);
                        if (!level.getBlockState(bp).isAir()) blocker = bp;
                    }
                }
                if (++walkTicks > 1200) {
                    stop(mc, "Utknal podczas marszu do przodu - stop.");
                    return;
                }
                if (blocker != null) {
                    mine(mc, p, blocker, false); // stoimy i kopiemy to, co blokuje droge
                    return;
                }
                smoothLook(p, fwdYaw + BACK_YAW_OFFSET, BACK_PITCH);
                digCrosshair(mc, p);
                if (!active) return;
                double lat = Mth.clamp((width - 1 - t) * 2.0, -0.6, 0.6); // trzymaj sie prawej kolumny
                moveToward(mc, p, fwd.getStepX() + right.getStepX() * lat,
                    fwd.getStepZ() + right.getStepZ() * lat, false);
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
     * Faza 2: idzie do dalekiego prawego rogu (ostatni rzad, ostatnia kolumna), centruje sie na srodku bloku
     * (ostatnie centymetry na shifcie) i plynnie ustawia glowe idealnie w gore -> faza 3.
     */
    private void phaseCorner(Minecraft mc, LocalPlayer p) {
        Vec3 c = Vec3.atBottomCenterOf(areaCell(length - 1, width - 1));
        double dx = c.x - p.getX();
        double dz = c.z - p.getZ();
        double dist = Math.sqrt(dx * dx + dz * dz);
        checkProgress(mc, 520000 + cornerState);
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 2: " + (cornerState == 0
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
            p.displayClientMessage(Component.literal("Faza 3: punkt " + (wpIdx + 1) + "/" + wps.length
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

    private void phaseCleanup(Minecraft mc, LocalPlayer p) {
        BlockPos left = findLeftover(mc.level);
        if (left == null) {
            phase = PH_HOME; // wszystko wykopane - wracamy na miejsce startu
            homeState = 0;
            walkTicks = 0;
            curTarget = null;
            progressTicks = 0;
            lastKey = -1;
            return;
        }
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 4: sprzatam " + left.toShortString()), true);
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
                tx = homeX;
                tz = homeZ;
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

    /**
     * Ile jest "blokow przed soba": dla kazdej kolumny obszaru liczy promien z oczu postaci (prosto oraz pod katem
     * ze zdjecia) i zlicza trafienia w niepuste bloki z obszaru. 0 = nie ma juz czego kopac.
     */
    private int blocksInFront(Level level, LocalPlayer p) {
        float[][] rots = {{fwdYaw, 0f}, {fwdYaw + BACK_YAW_OFFSET, BACK_PITCH}};
        int hits = 0;
        for (int b = 0; b < width; b++) {
            Vec3 eye = Vec3.atBottomCenterOf(areaCell(rowA, b)).add(0, 1.62, 0);
            for (float[] r : rots) {
                float pr = r[1] * ((float) Math.PI / 180F);
                float yr = -r[0] * ((float) Math.PI / 180F);
                Vec3 look = new Vec3(Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
                Vec3 end = eye.add(look.x * 4.5, look.y * 4.5, look.z * 4.5);
                BlockHitResult h = level.clip(new ClipContext(eye, end,
                    ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, p));
                if (h != null && h.getType() == HitResult.Type.BLOCK && inArea(h.getBlockPos())
                    && !level.getBlockState(h.getBlockPos()).isAir()) {
                    hits++;
                }
            }
        }
        return hits;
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

    /** Najblizszy niepusty blok (nogi/glowa) w 3 ostatnich kolumnach i rzedach rowA..rowA+ADVANCE_BLOCKS, w zasiegu reki. */
    private BlockPos leftoverNearRightEnd(Level level, LocalPlayer p) {
        Vec3 eye = p.getEyePosition();
        int low = Math.min(2, height);
        BlockPos best = null;
        double bd = 4.3 * 4.3;
        for (int a = rowA; a <= Math.min(length - 1, rowA + ADVANCE_BLOCKS); a++) {
            for (int b = Math.max(0, width - 3); b < width; b++) {
                for (int y = 0; y < low; y++) {
                    BlockPos bp = areaCell(a, b).above(y);
                    if (level.getBlockState(bp).isAir()) continue;
                    double d = Vec3.atCenterOf(bp).distanceToSqr(eye);
                    if (d < bd) {
                        bd = d;
                        best = bp;
                    }
                }
            }
        }
        return best;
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
