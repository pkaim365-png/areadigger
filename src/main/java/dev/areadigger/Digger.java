package dev.areadigger;

import net.minecraft.client.Minecraft;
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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Kopie prostopadloscian: dlugosc (przed siebie) x szerokosc (w prawo) x wysokosc (w gore).
 *
 * Ustawienie: stan W LEWYM ROGU obszaru (komorka startowa nalezy do obszaru), twarza w kierunku kopania.
 *
 * Faza 1 (2 dolne warstwy): gracz idzie w prawo wzdluz rzedu i kopie blok 2x2 (2 w glab, 2 w gore) przed soba,
 *   z plynnym obracaniem glowy w strone kopanego bloku. Po dojsciu do konca rzedu robi 2 kroki do przodu
 *   i wraca w druga strone.
 * Faza 2 (gorne warstwy): gracz patrzy w gore i biegnie po wykopanej podlodze od punktu do punktu;
 *   z kazdego punktu kopie kolumny w promieniu 1 komorki (3x3) i od razu rusza dalej.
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
    private BlockPos curTarget;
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
            + (phase == 1 ? ", rzad " + (row + 1) + "/" + rows()
            : phase == 2 && wps != null ? ", punkt " + wpIdx + "/" + wps.length : "");
    }

    public void begin(LocalPlayer p, int l, int w, int h) {
        start = p.blockPosition();
        // yaw: 0 = poludnie, 90 = zachod, 180 = polnoc, 270 = wschod
        Direction[] hor = {Direction.SOUTH, Direction.WEST, Direction.NORTH, Direction.EAST};
        int q = Mth.floor(p.getYRot() / 90.0 + 0.5) & 3;
        fwd = hor[q];
        right = hor[(q + 1) & 3];
        fwdYaw = q * 90f;
        length = l;
        width = w;
        height = h;
        phase = 1;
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
        mc.options.keyUp.setDown(false);
        mc.options.keyDown.setDown(false);
        mc.options.keyLeft.setDown(false);
        mc.options.keyRight.setDown(false);
        mc.options.keySprint.setDown(false);
    }

    public void tick(Minecraft mc) {
        if (!active) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) {
            active = false;
            return;
        }
        releaseMove(mc);
        if (mc.screen != null) return; // otwarte okno = pauza
        if (!p.isAlive() || p.getHealth() < 6f) {
            stop(mc, "Za malo HP - stop.");
            return;
        }

        runTimers(p);
        if (handleEat(mc, p)) return;
        handleRepair(p);

        tickCounter++;
        if (phase == 1) phase1(mc, p);
        else if (phase == 2) phase2(mc, p);
        else phase3(mc, p);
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
        boolean rightward = row % 2 == 0;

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
            smoothLook(p, fwdYaw, 10f); // brak celu - patrz spokojnie przed siebie
            if (!moving && ++stuckTicks > 60) {
                stop(mc, "Nie moge dosiegnac blokow w kolumnie " + bcol + " - stop.");
            }
        }
    }

    // ------------------------------------------------------------------ faza 2

    private int wpCoord(int i, int size) {
        return Math.min(1 + 3 * i, Math.max(0, size - 2));
    }

    private void beginPhase2(Minecraft mc, LocalPlayer p) {
        curTarget = null;
        if (height <= 2) {
            phase = 3;
            return;
        }
        int na = (length + 2) / 3;
        int nb = (width + 2) / 3;
        wps = new int[na * nb][2];
        boolean highB = tCoord(p) > (width - 1) / 2.0;
        int n = 0;
        for (int k = 0; k < na; k++) {
            int i = na - 1 - k; // zaczynamy od dalekiego konca (tam jestesmy po fazie 1)
            boolean dirHigh = (k % 2 == 0) == highB;
            for (int m = 0; m < nb; m++) {
                int j = dirHigh ? nb - 1 - m : m;
                wps[n][0] = wpCoord(i, length);
                wps[n][1] = wpCoord(j, width);
                n++;
            }
        }
        wpIdx = 0;
        pass = 0;
        phase = 2;
        walkTicks = 0;
        stuckTicks = 0;
        lastKey = -1;
    }

    /** Gorne warstwy (3x3 komorki wokol punktu trasy). */
    private List<BlockPos> wpCands(int idx) {
        int lowLayers = Math.min(2, height);
        int wa = wps[idx][0];
        int wb = wps[idx][1];
        List<BlockPos> cands = new ArrayList<>();
        for (int a = Math.max(0, wa - 1); a <= Math.min(length - 1, wa + 1); a++) {
            for (int b = Math.max(0, wb - 1); b <= Math.min(width - 1, wb + 1); b++) {
                BlockPos c = areaCell(a, b);
                for (int y = lowLayers; y < height; y++) cands.add(c.above(y));
            }
        }
        return cands;
    }

    /** Gorne warstwy w poblizu gracza (5x5 komorek) - tu kopiemy w biegu. */
    private List<BlockPos> nearCands(LocalPlayer p) {
        int lowLayers = Math.min(2, height);
        int pa = (int) Math.floor(sCoord(p) + 0.5);
        int pb = (int) Math.floor(tCoord(p) + 0.5);
        List<BlockPos> cands = new ArrayList<>();
        for (int a = Math.max(0, pa - 2); a <= Math.min(length - 1, pa + 2); a++) {
            for (int b = Math.max(0, pb - 2); b <= Math.min(width - 1, pb + 2); b++) {
                BlockPos c = areaCell(a, b);
                for (int y = lowLayers; y < height; y++) cands.add(c.above(y));
            }
        }
        return cands;
    }

    private boolean upperLeft(Level level) {
        int lowLayers = Math.min(2, height);
        for (int y = lowLayers; y < height; y++) {
            for (int a = 0; a < length; a++) {
                for (int b = 0; b < width; b++) {
                    if (!level.getBlockState(areaCell(a, b).above(y)).isAir()) return true;
                }
            }
        }
        return false;
    }

    /**
     * Faza 2: ciagly bieg po trasie (waz). Postac nigdy sie nie zatrzymuje na punktach - przebiega przez nie
     * i kopie w locie wszystko nad soba w promieniu 2 komorek. Jesli po calej trasie cos zostalo,
     * biegnie trase jeszcze raz w druga strone (max 4 dodatkowe przejscia), a reszte zbierze faza 3.
     */
    private void phase2(Minecraft mc, LocalPlayer p) {
        Level level = mc.level;
        double dx, dz;
        while (true) {
            if (wpIdx >= wps.length) {
                if (pass < 4 && upperLeft(level)) {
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
            if (allAir(level, wpCands(wpIdx))) {
                wpIdx++;
                walkTicks = 0;
                continue;
            }
            Vec3 c = Vec3.atBottomCenterOf(areaCell(wps[wpIdx][0], wps[wpIdx][1]));
            dx = c.x - p.getX();
            dz = c.z - p.getZ();
            if (Math.sqrt(dx * dx + dz * dz) < 0.7) { // doszlismy - lecimy dalej, bez zatrzymywania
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

        // biegniemy: glowa plynnie w gore, cialo w strone punktu
        float heading = (float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
        smoothLook(p, heading, -90f);
        moveToward(mc, p, dx, dz, p.getFoodData().getFoodLevel() > 6);
        if (++walkTicks > 400) {
            stop(mc, "Utknal w drodze do punktu " + wpIdx + " - stop.");
            return;
        }

        BlockPos target = pick(mc, p, nearCands(p));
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
            stop(mc, "Gotowe! Zadnego bloku nie zostalo w obszarze.");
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

    /** Plynny obrot glowy w strone zadanego yaw/pitch (z lekka zmienna predkoscia). */
    private void smoothLook(LocalPlayer p, float targetYaw, float targetPitch) {
        float dy = Mth.wrapDegrees(targetYaw - p.getYRot());
        float dp = targetPitch - p.getXRot();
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
            float wantYaw = hdist < 0.35 ? p.getYRot() : (float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90f;
            float wantPitch = (float) -(Mth.atan2(dy, hdist) * 180.0 / Math.PI);
            smoothLook(p, wantYaw, wantPitch);
            if (Math.abs(Mth.wrapDegrees(wantYaw - p.getYRot())) > 12f
                || Math.abs(wantPitch - p.getXRot()) > 12f) {
                return; // glowa jeszcze sie obraca
            }
        }

        // strona bloku zwrocona do gracza
        Direction side = Direction.UP;
        double bestDot = -1e9;
        for (Direction d : Direction.values()) {
            double dot = d.getStepX() * -dx + d.getStepY() * -dy + d.getStepZ() * -dz;
            if (dot > bestDot) {
                bestDot = dot;
                side = d;
            }
        }

        mc.gameMode.continueDestroyBlock(pos, side);
        p.swing(InteractionHand.MAIN_HAND);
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
