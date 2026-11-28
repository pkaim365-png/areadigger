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
 * Faza 0 (wejscie): wykopuje komorke w rogu, wchodzi do niej na shifcie, plynnie obraca glowe w prawo
 *   i kopie pasek 1x2 wzdluz przedniej krawedzi na cala szerokosc; na koniec staje idealnie na srodku bloku
 *   w prawym rogu i patrzy idealnie do przodu, a potem (krok 5) idzie w lewo do konca obszaru nie zatrzymujac sie
 *   i kopie blok pod celownikiem (dziala tez w tle).
 *
 * Faza 1 (2 dolne warstwy): gracz idzie bokiem (pierwszy rzad w lewo) wzdluz rzedu i kopie blok 2x2 (2 w glab, 2 w gore) przed soba,
 *   z plynnym obracaniem glowy w strone kopanego bloku. Po dojsciu do konca rzedu robi 2 kroki do przodu
 *   i wraca w druga strone.
 * Faza 2 (gorne warstwy): glowa zablokowana prosto w gore, gracz chodzi wezykiem po wykopanej podlodze
 *   (bez zatrzymywania) i kopie tylko bloki bezposrednio nad soba.
 * Faza 3: kontrola - jesli gdziekolwiek w obszarze zostal blok (np. spadl zwir), idzie i go kopie.
 */
public class Digger {
    private final Config cfg;
    private final java.util.Random rnd = new java.util.Random();

    private boolean active;
    private BlockPos start;
    private Direction fwd, right;
    private float fwdYaw;
    private int length, width, height;
    private int phase;
    private int row, colPtr, wpIdx;
    private int[][] wps;
    private int pass;
    private int preState;
    private double homeX, homeZ;
    private float homeYaw, homePitch;
    private int homeState;
    private int cycle = 1;
    private boolean yawLocked;
    private float lookYaw;
    private BlockPos curTarget;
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
        return "Aktywny: " + length + "x" + width + "x" + height + ", faza " + phase
            + (phase == 0 ? ", wejscie, krok " + (preState + 1) + "/6" : phase == 1 ? ", rzad " + (row + 1) + "/" + rows()
            : phase == 2 && wps != null ? ", punkt " + wpIdx + "/" + wps.length
            : phase == 4 ? ", powrot na miejsce startu"
            : phase == 5 ? ", czekam na odnowienie (cykl " + cycle + ")" : "");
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
        phase = 0;
        preState = 0;
        row = 0;
        colPtr = 0;
        wpIdx = 0;
        wps = null;
        curTarget = null;
        tickCounter = 0;
        walkTicks = 0;
        stuckTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        eatState = 0;
        eatCooldown = 0;
        noFoodWarned = false;
        long now = System.currentTimeMillis();
        lastRepair = now;
        for (int i = 0; i < 3; i++) lastTimer[i] = now;
        active = true;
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
        yawLocked = phase <= 1;
        if (phase == 0) phase0(mc, p);
        else if (phase == 1) phase1(mc, p);
        else if (phase == 2) phase2(mc, p);
        else if (phase == 3) phase3(mc, p);
        else if (phase == 4) phase4(mc, p);
        else phase5(mc, p);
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

    private int rows() {
        return Math.max(1, length / 2);
    }

    private void checkProgress(Minecraft mc, int key) {
        if (key != lastKey) {
            lastKey = key;
            progressTicks = 0;
        } else if (++progressTicks > 1800) {
            stop(mc, "Brak postepu przez 90 s - stop.");
        }
    }

    // ------------------------------------------------------------------ faza 0 (wejscie)

    private float rightYaw() {
        return Mth.wrapDegrees(fwdYaw + 90f);
    }

    /**
     * Wejscie: 0) kopie komorke w rogu (2 wysokosci), 1) wchodzi do niej,
     * 2) plynnie obraca glowe o 90 stopni w prawo, 3) kopie pasek 1x2 wzdluz przedniej krawedzi
     * na cala szerokosc, 4) obraca glowe z powrotem do przodu i zaczyna faze 1 (od prawej, w lewo).
     */
    private void phase0(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        int lowLayers = Math.min(2, height);
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Wejscie: krok " + (preState + 1) + "/6"), true);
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
                    preState = 4;
                    curTarget = null;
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
            case 4: {
                // krok 4: idealnie na srodek komorki w prawym rogu i spojrzenie idealnie do przodu
                lookYaw = fwdYaw;
                checkProgress(mc, 504000);
                Vec3 c = Vec3.atBottomCenterOf(areaCell(0, width - 1));
                double dx = c.x - p.getX();
                double dz = c.z - p.getZ();
                double dist = Math.sqrt(dx * dx + dz * dz);
                boolean posOk = dist < 0.05;
                smoothLook(p, fwdYaw, 0f);
                if (!posOk) {
                    if (dist < 0.6) mc.options.keyShift.setDown(true); // ostatnie centymetry na shifcie
                    moveToward(mc, p, dx, dz, false);
                    if (++walkTicks > 1200) {
                        stop(mc, "Nie moge wycentrowac sie w rogu - stop.");
                    }
                    return;
                }
                float dyaw = Mth.wrapDegrees(fwdYaw - p.getYRot());
                if (Math.abs(dyaw) < 0.6f && Math.abs(p.getXRot()) < 0.6f) {
                    p.setYRot(p.getYRot() + dyaw); // dokladnie do przodu
                    p.setXRot(0f);                 // dokladnie poziomo
                    preState = 5; // -> krok 5: przejscie w lewo
                    walkTicks = 0;
                    progressTicks = 0;
                    lastKey = -1;
                }
                return;
            }
            case 5: {
                // krok 5: glowa nieruchoma (idealnie do przodu), idzie w lewo bez zatrzymywania do konca obszaru
                // i caly czas kopie blok pod celownikiem (tak jak przy trzymanym LPM, ale bez klawisza myszy -
                // dziala tez, gdy okno gry jest w tle)
                lookYaw = fwdYaw;
                double t = tCoord(p);
                if (t <= 0.12) {
                    preState = 6;
                    return;
                }
                checkProgress(mc, 505000 + (int) Math.floor(t));
                if (tickCounter % 20 == 0) {
                    p.displayClientMessage(Component.literal("Wejscie: przejscie w lewo, kolumna "
                        + (int) Math.floor(t + 0.5) + " -> 0"), true);
                }
                digCrosshair(mc, p);
                if (!active) return; // digCrosshair moglo zatrzymac moda
                double corr = Mth.clamp(-sCoord(p) * 3.0, -0.6, 0.6); // lekka korekta dryfu przod/tyl
                double mx = -right.getStepX() + fwd.getStepX() * corr;
                double mz = -right.getStepZ() + fwd.getStepZ() * corr;
                moveToward(mc, p, mx, mz, false);
                if (++walkTicks > 800) {
                    stop(mc, "Utknal podczas przejscia w lewo - stop.");
                }
                return;
            }
            default: {
                // koniec wejscia - faza 1 (zaczyna od lewego konca, bo tam jestesmy)
                lookYaw = fwdYaw;
                phase = 1;
                row = 0;
                colPtr = 0;
                curTarget = null;
                tickCounter = 0;
                stuckTicks = 0;
                progressTicks = 0;
                lastKey = -1;
            }
        }
    }

    // ------------------------------------------------------------------ faza 1

    private int colIndex(int k, boolean rightward) {
        return rightward ? k : width - 1 - k;
    }

    /** Bloki do wykopania "w kolumnie bc" dla danego rzedu: komorka na ktorej stoimy + 2x2 przed nami. */
    private List<BlockPos> columnBlocks(int r, int bc, int lowLayers) {
        List<BlockPos> list = new ArrayList<>(8);
        BlockPos st = start.relative(fwd, 2 * r).relative(right, bc);
        for (int y = 0; y < lowLayers; y++) list.add(st.above(y));
        for (int a = 2 * r + 1; a <= 2 * r + 2 && a < length; a++) {
            BlockPos c = areaCell(a, bc);
            for (int y = 0; y < lowLayers; y++) list.add(c.above(y));
        }
        return list;
    }

    private boolean allAir(Level level, List<BlockPos> blocks) {
        for (BlockPos b : blocks) {
            if (!level.getBlockState(b).isAir()) return false;
        }
        return true;
    }

    private void phase1(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        int rows = rows();
        int lowLayers = Math.min(2, height);

        if (row >= rows) {
            beginPhase2(mc, p);
            return;
        }
        lookYaw = fwdYaw;
        boolean rightward = row % 2 == 0; // po przejsciu w lewo (faza 0) stoimy na lewym koncu - rzad 0 idzie w prawo

        while (colPtr < width && allAir(level, columnBlocks(row, colIndex(colPtr, rightward), lowLayers))) {
            colPtr++;
        }
        if (colPtr >= width) {
            row++;
            colPtr = 0;
            curTarget = null;
            return;
        }
        int bcol = colIndex(colPtr, rightward);
        checkProgress(mc, row * 1000 + colPtr);

        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 1: rzad " + (row + 1) + "/" + rows
                + "  kolumna " + (colPtr + 1) + "/" + width), true);
        }

        // podloga pod komorka, do ktorej idziemy
        BlockPos standing = start.relative(fwd, 2 * row).relative(right, bcol);
        BlockPos floor = standing.below();
        if (level.getBlockState(floor).isAir() || !level.getFluidState(floor).isEmpty()) {
            stop(mc, "Brak stalej podlogi pod " + standing.toShortString() + " - stop.");
            return;
        }

        // kandydaci: biezaca kolumna i 2 nastepne (kopiemy "z wyprzedzeniem")
        List<BlockPos> cands = new ArrayList<>();
        for (int k = colPtr; k < Math.min(width, colPtr + 3); k++) {
            cands.addAll(columnBlocks(row, colIndex(k, rightward), lowLayers));
        }
        BlockPos target = pick(mc, p, cands);

        // ruch: najpierw na linie rzedu (do przodu), potem bokiem do pierwszej niedokopanej kolumny
        // (klawisze dobierane wzgledem aktualnego obrotu glowy, wiec glowa moze sie swobodnie obracac)
        double s = sCoord(p);
        double t = tCoord(p);
        boolean moving = true;
        if (s < 2.0 * row - 0.05) {
            moveToward(mc, p, fwd.getStepX(), fwd.getStepZ(), false);
        } else if (t < bcol - 0.3) {
            moveToward(mc, p, right.getStepX(), right.getStepZ(), false);
        } else if (t > bcol + 0.3) {
            moveToward(mc, p, -right.getStepX(), -right.getStepZ(), false);
        } else {
            moving = false;
        }

        if (target != null) {
            stuckTicks = 0;
            mine(mc, p, target, false);
        } else {
            smoothLook(p, fwdYaw, 10f); // brak celu - patrz przed siebie
            if (!moving && ++stuckTicks > 60) {
                stop(mc, "Nie moge dosiegnac blokow w kolumnie " + bcol + " - stop.");
            }
        }
    }

    // ------------------------------------------------------------------ faza 2

    private void beginPhase2(Minecraft mc, LocalPlayer p) {
        curTarget = null;
        if (height <= 2) {
            phase = 3;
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
        phase = 2;
        walkTicks = 0;
        stuckTicks = 0;
        lastKey = -1;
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
     * Faza 2: glowa zablokowana prosto w gore (bez obracania), postac chodzi wezykiem po calym obszarze
     * (przod/tyl/lewo/prawo, bez zatrzymywania) i kopie tylko bloki bezposrednio nad soba.
     * Jesli po calej trasie cos zostalo, idzie trase jeszcze raz w druga strone (max 8 dodatkowych
     * przejsc), a reszte zbierze faza 3.
     */
    private void phase2(Minecraft mc, LocalPlayer p) {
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
                phase = 3;
                curTarget = null;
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
            p.displayClientMessage(Component.literal("Faza 2: punkt " + (wpIdx + 1) + "/" + wps.length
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

    private void phase3(Minecraft mc, LocalPlayer p) {
        BlockPos left = findLeftover(mc.level);
        if (left == null) {
            phase = 4; // wszystko wykopane - wracamy na miejsce startu
            homeState = 0;
            walkTicks = 0;
            curTarget = null;
            progressTicks = 0;
            lastKey = -1;
            return;
        }
        if (tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza 3: sprzatam " + left.toShortString()), true);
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
    private void phase4(Minecraft mc, LocalPlayer p) {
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
                phase = 5;
                tickCounter = 0;
                p.displayClientMessage(Component.literal("[AreaDigger] Wrocilem (cykl " + cycle
                    + " gotowy). Czekam na odnowienie obszaru."), false);
            } else {
                stop(mc, "Gotowe! Wrocilem na miejsce startu.");
            }
        }
    }

    // ------------------------------------------------------------------ faza 5 (czekanie na odnowienie)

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
        phase = 0;
        preState = 0;
        row = 0;
        colPtr = 0;
        wpIdx = 0;
        pass = 0;
        wps = null;
        curTarget = null;
        tickCounter = 0;
        walkTicks = 0;
        stuckTicks = 0;
        progressTicks = 0;
        lastKey = -1;
        homeState = 0;
    }

    /** Stoi na miejscu startu i co sekunde sprawdza, czy obszar sie odnowil (timery i jedzenie dzialaja dalej). */
    private void phase5(Minecraft mc, LocalPlayer p) {
        if (tickCounter % 20 != 0) return;
        if (regrown(mc.level)) {
            p.displayClientMessage(Component.literal("[AreaDigger] Obszar sie odnowil - start cyklu " + (cycle + 1) + "."), false);
            restart();
            return;
        }
        p.displayClientMessage(Component.literal("Czekam na odnowienie obszaru... (cykl " + cycle + " gotowy)"), true);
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
            if (cfg.autoRepair) return false; // czekamy na naprawe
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
