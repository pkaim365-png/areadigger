package dev.areadigger;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;

/**
 * Okno po /dig start: wybor liczby generatorow (1-5) i wspolrzednych (X Y Z) bloku startowego generatorow 2-5:
 * to blok PRZED lewym rogiem generatora, na ktorym stoisz zaczynajac kopanie (tak jak w F3 "Block:").
 * Wysokosc Y jest po dojsciu na miejsce korygowana wg faktycznej pozycji postaci.
 */
public class SetupScreen extends Screen {
    private final Config cfg;
    private final Digger digger;
    private final int len, wid, hei;
    private int count;
    private final String[] vals = new String[4];
    private String error = "";

    public SetupScreen(Config cfg, Digger digger, int len, int wid, int hei) {
        super(Component.literal("AreaDigger"));
        this.cfg = cfg;
        this.digger = digger;
        this.len = len;
        this.wid = wid;
        this.hei = hei;
        this.count = Mth.clamp(cfg.genCount, 1, 5);
        for (int i = 0; i < 4; i++) vals[i] = cfg.genCoords[i];
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        this.addRenderableWidget(Button.builder(Component.literal("Liczba generatorow: " + count), b -> {
            count = count % 5 + 1;
            error = "";
            this.rebuildWidgets();
        }).bounds(cx - 100, 50, 200, 20).build());

        int y = 95;
        for (int g = 2; g <= count; g++) {
            final int idx = g - 2;
            EditBox box = new EditBox(this.font, cx - 100, y, 200, 20, Component.literal("Generator " + g));
            box.setMaxLength(60);
            box.setHint(Component.literal("Generator " + g + ": X Y Z (lub X Z)"));
            box.setValue(vals[idx]);
            box.setResponder(t -> vals[idx] = t);
            this.addRenderableWidget(box);
            y += 28;
        }
        y += 8;
        this.addRenderableWidget(Button.builder(Component.literal("Start"), b -> onStart())
            .bounds(cx - 102, y, 100, 20).build());
        this.addRenderableWidget(Button.builder(Component.literal("Anuluj"), b -> this.onClose())
            .bounds(cx + 2, y, 100, 20).build());
    }

    private void onStart() {
        List<BlockPos> extra = new ArrayList<>();
        LocalPlayer pl = this.minecraft.player;
        int curY = pl != null ? pl.blockPosition().getY() : 64;
        for (int g = 2; g <= count; g++) {
            String[] parts = vals[g - 2].trim().split("[ ,;]+");
            try {
                if (parts.length == 3) { // X Y Z
                    extra.add(new BlockPos(Mth.floor(Double.parseDouble(parts[0])),
                        Mth.floor(Double.parseDouble(parts[1])), Mth.floor(Double.parseDouble(parts[2]))));
                } else if (parts.length == 2) { // X Z - wysokosc zostanie ustalona po dojsciu na miejsce
                    extra.add(new BlockPos(Mth.floor(Double.parseDouble(parts[0])), curY,
                        Mth.floor(Double.parseDouble(parts[1]))));
                } else {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                error = "Generator " + g + ": wpisz X Y Z albo samo X Z (np. 100 64 -250 lub -106 -105)";
                return;
            }
        }
        cfg.genCount = count;
        for (int i = 0; i < 4; i++) cfg.genCoords[i] = vals[i].trim();
        cfg.save();
        LocalPlayer p = this.minecraft.player;
        this.onClose();
        if (p == null) return;
        digger.begin(p, len, wid, hei, extra);
        p.displayClientMessage(Component.literal("[AreaDigger] Start: " + count + " x " + len + "x" + wid + "x" + hei
            + " (stoisz w lewym rogu generatora 1, twarza w kierunku kopania). Zatrzymanie: /dig stop"), false);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partial) {
        super.render(g, mouseX, mouseY, partial);
        int cx = this.width / 2;
        g.drawCenteredString(this.font, Component.literal("AreaDigger " + len + "x" + wid + "x" + hei), cx, 14, 0xFFFFFFFF);
        LocalPlayer p = this.minecraft.player;
        if (p != null) {
            BlockPos bp = p.blockPosition();
            g.drawCenteredString(this.font, Component.literal("Generator 1 = tu, gdzie stoisz: "
                + bp.getX() + " " + bp.getY() + " " + bp.getZ()), cx, 30, 0xFFAAAAAA);
        }
        if (count > 1) {
            g.drawCenteredString(this.font, Component.literal("Generatory 2-" + count + ": blok przed lewym rogiem (tam gdzie startuje kopanie)"),
                cx, 80, 0xFFFFFFFF);
        }
        if (!error.isEmpty()) {
            g.drawCenteredString(this.font, Component.literal(error), cx, this.height - 24, 0xFFFF5555);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
