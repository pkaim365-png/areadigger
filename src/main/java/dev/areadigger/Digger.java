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

/**
 * Kopie prostopadloscian: dlugosc (przed siebie) x szerokosc (w prawo) x wysokosc (w gore od stop gracza).
 *
 * Faza 1: dwie dolne warstwy naraz (tunel 2-blokowy, "wezykiem").
 * Faza 2: pozostale warstwy - gracz patrzy prosto w gore i kopie kolumne nad soba,
 *         idac wezykiem z powrotem po wykopanej podlodze.
 */
public class Digger {
    private final Config cfg;

    private boolean active;
    private BlockPos start;
    private Direction fwd, right;
    private int length, width, height;
    private int phase;
    private int idx, tickCounter, walkTicks, stuckTicks;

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
            + ", blok " + idx + "/" + (length * width);
    }

    public void begin(LocalPlayer p, int l, int w, int h) {
        start = p.blockPosition();
        // yaw: 0 = poludnie, 90 = zachod, 180 = polnoc, 270 = wschod
        Direction[] hor = {Direction.SOUTH, Direction.WEST, Direction.NORTH, Direction.EAST};
        int q = Mth.floor(p.getYRot() / 90.0 + 0.5) & 3;
        fwd = hor[q];
        right = hor[(q + 1) & 3];
        length = l;
        width = w;
        height = h;
        phase = 1;
        idx = 0;
        tickCounter = 0;
        walkTicks = 0;
        stuckTicks = 0;
        eatState = 0;
        eatCooldown = 0;
        noFoodWarned = false;
        long now = System.currentTimeMillis();
        lastRepair = 0;
        for (int i = 0; i < 3; i++) lastTimer[i] = now;
        active = true;
    }

    public void stop(Minecraft mc, String msg) {
        boolean wasActive = active;
        active = false;
        if (mc.options != null) {
            mc.options.keyUp.setDown(false);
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

    /** Pozycja komorki (poziom stop) dla indeksu w wezyku. */
    private BlockPos cell(int i) {
        int b = i / length;
        int a = i % length;
        if (b % 2 == 1) a = length - 1 - a;
        return start.relative(fwd, a).relative(right, b);
    }

    public void tick(Minecraft mc) {
        if (!active) return;
        LocalPlayer p = mc.player;
        if (p == null || mc.level == null || mc.gameMode == null) {
            active = false;
            return;
        }
        mc.options.keyUp.setDown(false);
        if (mc.screen != null) return; // otwarte okno = pauza
        if (!p.isAlive() || p.getHealth() < 6f) {
            stop(mc, "Za malo HP - stop.");
            return;
        }

        runTimers(p);
        if (handleEat(mc, p)) return;
        handleRepair(p);
        work(mc, p);
    }

    // ------------------------------------------------------------------ praca

    private void work(Minecraft mc, LocalPlayer p) {
        int total = length * width;
        int lowLayers = Math.min(2, height);

        if (++tickCounter % 20 == 0) {
            p.displayClientMessage(Component.literal("Faza " + phase + "/" + (height > 2 ? 2 : 1)
                + "  blok " + idx + "/" + total), true);
        }

        if (idx >= total) {
            if (phase == 1 && height > 2) {
                phase = 2;
                idx = 0;
            } else {
                stop(mc, "Gotowe!");
                return;
            }
        }

        Level level = mc.level;
        BlockPos cur = cell(phase == 1 ? idx : total - 1 - idx);

        // 1) stopy i glowa w komorce musza byc wolne (kopiemy 2 warstwy naraz)
        for (int k = 0; k < lowLayers; k++) {
            BlockPos b = cur.above(k);
            if (!level.getBlockState(b).isAir()) {
                mine(mc, p, b, false);
                return;
            }
        }

        // 2) wejdz do komorki
        Vec3 c = Vec3.atBottomCenterOf(cur);
        double dx = c.x - p.getX();
        double dz = c.z - p.getZ();
        boolean inCell = p.blockPosition().equals(cur) && dx * dx + dz * dz < 0.12;
        if (!inCell) {
            BlockPos floor = cur.below();
            if (level.getBlockState(floor).isAir() || !level.getFluidState(floor).isEmpty()) {
                stop(mc, "Brak stalej podlogi pod " + cur.toShortString() + " - stop.");
                return;
            }
            if (dx * dx + dz * dz > 1e-4) {
                p.setYRot((float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90f);
            }
            if (phase == 2) p.setXRot(-90f);
            mc.options.keyUp.setDown(true);
            if (++walkTicks > 100) {
                stop(mc, "Utknal przy " + cur.toShortString() + " - stop.");
            }
            return;
        }
        walkTicks = 0;

        if (phase == 1) {
            idx++;
            return;
        }

        // 3) faza 2: patrz prosto w gore i kop kolumne nad komorka
        for (int k = lowLayers; k < height; k++) {
            BlockPos b = cur.above(k);
            if (!level.getBlockState(b).isAir()) {
                mine(mc, p, b, true);
                return;
            }
        }
        idx++;
    }

    /** Kopie jeden blok. lookUp = patrz prosto w gore. */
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
        if (dx * dx + dy * dy + dz * dz > 4.5 * 4.5) {
            if (++stuckTicks > 40) stop(mc, "Blok poza zasiegiem (" + pos.toShortString() + ") - stop.");
            return;
        }
        stuckTicks = 0;

        if (lookUp) {
            p.setXRot(-90f);
        } else {
            if (dx * dx + dz * dz > 1e-4) {
                p.setYRot((float) (Mth.atan2(dz, dx) * 180.0 / Math.PI) - 90f);
            }
            p.setXRot((float) -(Mth.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * 180.0 / Math.PI));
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
        Inventory inv = p.getInventory();
        ItemStack s = inv.getItem(inv.getSelectedSlot());
        if (!s.isDamageableItem()) return;
        long now = System.currentTimeMillis();
        if (percent(s) < cfg.repairPercent && now - lastRepair >= 10_000L) {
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
