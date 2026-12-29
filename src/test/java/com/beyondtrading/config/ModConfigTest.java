package com.beyondtrading.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModConfigTest {
    @Test
    void corruptConfigurationIsPreservedAndCannotSendPromptsOrAcceptWrites(@TempDir Path root) throws Exception {
        var file = root.resolve("config.json");
        for (var bad : List.of("{", "{}", "null", "{\"llm\":null}", "{\"llm\":{\"timeoutMs\":50}}")) {
            Files.writeString(file, bad);
            var config = ModConfig.load(file);
            assertEquals(0, config.llm.timeoutMs());
            assertFalse(config.update(LLMConfig.defaults()));
            assertEquals(bad, Files.readString(file));
        }
    }

    @Test
    void failureToSaveDoesNotPublishOrDestroyPriorSettings(@TempDir Path root) throws Exception {
        var file = root.resolve("config.json");
        var config = ModConfig.load(file);
        assertEquals(LLMConfig.defaults(), ModConfig.load(file).llm);
        var custom = new LLMConfig("http://localhost:1234/v1", "test", "fixture", 100);
        assertTrue(config.update(custom));
        assertEquals(custom, ModConfig.load(file).llm);
        Files.move(file, root.resolve("old.json"));
        Files.createDirectory(file);
        assertFalse(config.update(LLMConfig.defaults()));
        assertEquals(custom, config.llm);
        assertEquals(custom, ModConfig.load(root.resolve("old.json")).llm);
    }
}
