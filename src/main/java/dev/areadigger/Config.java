package dev.areadigger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;

/** Ustawienia zapisywane w config/areadigger.json */
public class Config {
    public boolean autoEat = true;
    public int eatBelow = 14;            // jedz gdy glod <= tej wartosci (0-20)
    public boolean autoRepair = false;
    public String repairCommand = "/repair";
    public int repairPercent = 20;       // prog wytrzymalosci (%) - uzywany przez Auto Replace
    public int repairMinutes = 15;       // co ile minut wysylac komende naprawy
    public boolean autoReplace = true;   // zamien kilof na lepszy z hotbara
    public boolean loop = true;          // po skonczeniu czekaj na odnowienie obszaru i kop od nowa
    public int loopPercent = 75;        // start nowego cyklu gdy tyle % obszaru znow jest wypelnione
    public int skipPercent = 50;         // generator wykopany (puste bloki) w wiecej niz tyle % jest pomijany
    public boolean skipFallbackLeast = false; // gdy wszystkie pozostale pominiete: false = wroc na start, true = idz do najmniej wykopanego
    public int genCount = 1;             // ile generatorow (1-5), zapamietane z okna ustawien
    public String[] genCoords = {"", "", "", ""}; // "X Y Z" startu generatorow 2-5
    public String[] timerCommands = {"", "", ""};
    public int[] timerMinutes = {1, 1, 1};

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("areadigger.json");
    }

    public static Config load() {
        try {
            Path p = path();
            if (Files.exists(p)) {
                Config c = GSON.fromJson(Files.readString(p), Config.class);
                if (c != null) {
                    c.fix();
                    return c;
                }
            }
        } catch (Exception ignored) {
        }
        Config c = new Config();
        c.save();
        return c;
    }

    public void save() {
        try {
            Files.writeString(path(), GSON.toJson(this));
        } catch (Exception ignored) {
        }
    }

    private void fix() {
        if (timerCommands == null || timerCommands.length != 3) timerCommands = new String[]{"", "", ""};
        if (timerMinutes == null || timerMinutes.length != 3) timerMinutes = new int[]{1, 1, 1};
        if (genCoords == null || genCoords.length != 4) genCoords = new String[]{"", "", "", ""};
        for (int i = 0; i < 4; i++) if (genCoords[i] == null) genCoords[i] = "";
        if (genCount < 1 || genCount > 5) genCount = 1;
        if (skipPercent < 0 || skipPercent > 100) skipPercent = 50;
        if (repairCommand == null) repairCommand = "/repair";
        if (repairMinutes <= 0) repairMinutes = 15;
        if (loopPercent < 1 || loopPercent > 100) loopPercent = 75;
    }
}
