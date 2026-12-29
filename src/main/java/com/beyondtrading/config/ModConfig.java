package com.beyondtrading.config;

import com.beyondtrading.BeyondTradingMod;
import com.beyondtrading.npc.data.AgentFiles;
import com.google.gson.JsonParseException;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

public class ModConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static ModConfig instance;
    private record Settings(LLMConfig llm) {}

    public volatile LLMConfig llm = LLMConfig.defaults();
    private transient Path file;
    private transient boolean unreadable;

    public static synchronized ModConfig get() {
        if (instance == null) {
            instance = load();
        }
        return instance;
    }

    public static synchronized void reload() {
        instance = load();
    }

    private static ModConfig load() {
        return load(FabricLoader.getInstance().getConfigDir().resolve("beyondtrading.json"));
    }

    static ModConfig load(Path file) {
        var config = new ModConfig();
        config.file = file;
        if (Files.notExists(file)) {
            config.update(config.llm);
            return config;
        }
        try {
            var saved = GSON.fromJson(Files.readString(file), Settings.class);
            if (saved == null || saved.llm == null || saved.llm.baseUrl() == null
                || saved.llm.model() == null || saved.llm.timeoutMs() <= 0) {
                throw new IOException("Incomplete local model configuration");
            }
            config.llm = saved.llm;
        } catch (IOException | JsonParseException error) {
            // Preserve credentials and avoid sending prompts to a default endpoint
            // when we cannot determine what the administrator configured.
            config.unreadable = true;
            config.llm = new LLMConfig("", "", "disabled", 0);
            BeyondTradingMod.LOGGER.warn("Preserving unreadable {}. Repair it and restart to enable local inference.", file);
        }
        return config;
    }

    /** Publish a setting to workers only after it is safely written. */
    public synchronized boolean update(LLMConfig next) {
        if (unreadable) return false;
        try {
            AgentFiles.replace(file, GSON.toJson(new Settings(next)));
            llm = next;
            return true;
        } catch (IOException e) {
            BeyondTradingMod.LOGGER.warn("Failed to save config", e);
            return false;
        }
    }
}
