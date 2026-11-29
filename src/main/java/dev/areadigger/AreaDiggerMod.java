package dev.areadigger;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.function.Consumer;

public class AreaDiggerMod implements ClientModInitializer {
    private static Config cfg;
    private static Digger digger;
    private static Runnable pendingOpen; // okno otwierane dopiero, gdy zamknie sie czat po wpisaniu komendy

    @Override
    public void onInitializeClient() {
        cfg = Config.load();
        digger = new Digger(cfg);
        ClientTickEvents.END_CLIENT_TICK.register(digger::tick);
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (pendingOpen != null && mc.screen == null) {
                Runnable r = pendingOpen;
                pendingOpen = null;
                r.run();
            }
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            LiteralArgumentBuilder<FabricClientCommandSource> root = ClientCommandManager.literal("dig");

            // /dig start [dlugosc szerokosc wysokosc]
            root.then(ClientCommandManager.literal("start")
                .executes(ctx -> start(ctx, 25, 25, 5))
                .then(ClientCommandManager.argument("length", IntegerArgumentType.integer(1, 200))
                .then(ClientCommandManager.argument("width", IntegerArgumentType.integer(1, 200))
                .then(ClientCommandManager.argument("height", IntegerArgumentType.integer(1, 6))
                    .executes(ctx -> start(ctx,
                        IntegerArgumentType.getInteger(ctx, "length"),
                        IntegerArgumentType.getInteger(ctx, "width"),
                        IntegerArgumentType.getInteger(ctx, "height")))))));

            root.then(ClientCommandManager.literal("stop").executes(ctx -> {
                digger.stop(Minecraft.getInstance(), "Zatrzymano.");
                return 1;
            }));

            root.then(ClientCommandManager.literal("status").executes(ctx -> {
                say(ctx, digger.status());
                return 1;
            }));

            root.then(ClientCommandManager.literal("config").executes(ctx -> {
                say(ctx, "Auto Eat: " + onOff(cfg.autoEat) + " (jedz przy glodzie <= " + cfg.eatBelow + ")");
                say(ctx, "Auto Repair: " + onOff(cfg.autoRepair) + " komenda: " + cfg.repairCommand
                    + " co " + cfg.repairMinutes + " min");
                say(ctx, "Auto Replace: " + onOff(cfg.autoReplace));
                say(ctx, "Pomijanie generatorow: wykopany > " + cfg.skipPercent + "%; gdy wszystkie pominiete: "
                    + (cfg.skipFallbackLeast ? "idz do najmniej wykopanego" : "wroc na start"));
                say(ctx, "Petla: " + onOff(cfg.loop) + " (nowy cykl gdy >= " + cfg.loopPercent + "% obszaru wrocilo)");
                for (int i = 0; i < 3; i++) {
                    String c = cfg.timerCommands[i];
                    say(ctx, "Timer " + (i + 1) + ": "
                        + ((c == null || c.isBlank()) ? "wylaczony" : c + " co " + cfg.timerMinutes[i] + " min"));
                }
                return 1;
            }));

            root.then(ClientCommandManager.literal("skippct")
                .then(ClientCommandManager.argument("value", IntegerArgumentType.integer(0, 100)).executes(ctx -> {
                    cfg.skipPercent = IntegerArgumentType.getInteger(ctx, "value");
                    cfg.save();
                    say(ctx, "Generator wykopany w wiecej niz " + cfg.skipPercent + "% (puste bloki) jest pomijany"
                        + (cfg.skipPercent >= 100 ? " (100 = nigdy nie pomijaj)" : ""));
                    return 1;
                })));

            root.then(ClientCommandManager.literal("skipmode")
                .then(ClientCommandManager.literal("home").executes(ctx -> {
                    cfg.skipFallbackLeast = false;
                    cfg.save();
                    say(ctx, "Gdy wszystkie pozostale generatory sa pominiete: wracam na pozycje startowa");
                    return 1;
                }))
                .then(ClientCommandManager.literal("least").executes(ctx -> {
                    cfg.skipFallbackLeast = true;
                    cfg.save();
                    say(ctx, "Gdy wszystkie pozostale generatory sa pominiete: ide do najmniej wykopanego");
                    return 1;
                })));

            root.then(ClientCommandManager.literal("gens").executes(ctx -> {
                for (String line : digger.generatorsReport(Minecraft.getInstance())) say(ctx, line);
                return 1;
            }));

            root.then(toggle("loop", v -> cfg.loop = v, "Petla (czekaj na odnowienie i kop od nowa)"));

            root.then(ClientCommandManager.literal("looppct")
                .then(ClientCommandManager.argument("value", IntegerArgumentType.integer(1, 100)).executes(ctx -> {
                    cfg.loopPercent = IntegerArgumentType.getInteger(ctx, "value");
                    cfg.save();
                    say(ctx, "Nowy cykl startuje gdy >= " + cfg.loopPercent + "% obszaru jest znow wypelnione");
                    return 1;
                })));

            root.then(toggle("eat", v -> cfg.autoEat = v, "Auto Eat"));
            root.then(toggle("repair", v -> cfg.autoRepair = v, "Auto Repair"));
            root.then(toggle("replace", v -> cfg.autoReplace = v, "Auto Replace"));

            root.then(ClientCommandManager.literal("eatlevel")
                .then(ClientCommandManager.argument("value", IntegerArgumentType.integer(0, 20)).executes(ctx -> {
                    cfg.eatBelow = IntegerArgumentType.getInteger(ctx, "value");
                    cfg.save();
                    say(ctx, "Jedz przy glodzie <= " + cfg.eatBelow);
                    return 1;
                })));

            root.then(ClientCommandManager.literal("repairpct")
                .then(ClientCommandManager.argument("value", IntegerArgumentType.integer(1, 90)).executes(ctx -> {
                    cfg.repairPercent = IntegerArgumentType.getInteger(ctx, "value");
                    cfg.save();
                    say(ctx, "Prog wytrzymalosci: " + cfg.repairPercent + "%");
                    return 1;
                })));

            root.then(ClientCommandManager.literal("repairdelay")
                .then(ClientCommandManager.argument("minutes", IntegerArgumentType.integer(1, 600)).executes(ctx -> {
                    cfg.repairMinutes = IntegerArgumentType.getInteger(ctx, "minutes");
                    cfg.save();
                    say(ctx, "Naprawa co " + cfg.repairMinutes + " min");
                    return 1;
                })));

            root.then(ClientCommandManager.literal("repaircmd")
                .then(ClientCommandManager.argument("command", StringArgumentType.greedyString()).executes(ctx -> {
                    cfg.repairCommand = StringArgumentType.getString(ctx, "command");
                    cfg.save();
                    say(ctx, "Komenda naprawy: " + cfg.repairCommand);
                    return 1;
                })));

            // /dig timer <1-3> off   |   /dig timer <1-3> <minuty> <komenda...>
            root.then(ClientCommandManager.literal("timer")
                .then(ClientCommandManager.argument("n", IntegerArgumentType.integer(1, 3))
                    .then(ClientCommandManager.literal("off").executes(ctx -> {
                        int n = IntegerArgumentType.getInteger(ctx, "n") - 1;
                        cfg.timerCommands[n] = "";
                        cfg.save();
                        say(ctx, "Timer " + (n + 1) + " wylaczony.");
                        return 1;
                    }))
                    .then(ClientCommandManager.argument("minutes", IntegerArgumentType.integer(1, 600))
                        .then(ClientCommandManager.argument("command", StringArgumentType.greedyString())
                            .executes(ctx -> {
                                int n = IntegerArgumentType.getInteger(ctx, "n") - 1;
                                cfg.timerMinutes[n] = IntegerArgumentType.getInteger(ctx, "minutes");
                                cfg.timerCommands[n] = StringArgumentType.getString(ctx, "command");
                                cfg.save();
                                say(ctx, "Timer " + (n + 1) + ": " + cfg.timerCommands[n]
                                    + " co " + cfg.timerMinutes[n] + " min");
                                return 1;
                            })))));

            dispatcher.register(root);
        });
    }

    private static int start(CommandContext<FabricClientCommandSource> ctx, int l, int w, int h) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return 0;
        // okno otwieramy w nastepnym ticku (czat zamyka sie po wykonaniu komendy i zamknalby okno od razu)
        pendingOpen = () -> mc.setScreen(new SetupScreen(cfg, digger, l, w, h));
        return 1;
    }

    private static LiteralArgumentBuilder<FabricClientCommandSource> toggle(String name, Consumer<Boolean> setter, String label) {
        return ClientCommandManager.literal(name)
            .then(ClientCommandManager.argument("value", BoolArgumentType.bool()).executes(ctx -> {
                boolean v = BoolArgumentType.getBool(ctx, "value");
                setter.accept(v);
                cfg.save();
                say(ctx, label + ": " + onOff(v));
                return 1;
            }));
    }

    private static String onOff(boolean b) {
        return b ? "WLACZONE" : "wylaczone";
    }

    private static void say(CommandContext<FabricClientCommandSource> ctx, String msg) {
        ctx.getSource().sendFeedback(Component.literal("[AreaDigger] " + msg));
    }
}
