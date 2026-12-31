package com.beyondtrading.entity;

import com.beyondtrading.npc.data.NPCData;
import com.beyondtrading.npc.data.Profession;
import net.minecraft.core.GlobalPos;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Initialize the agent only after vanilla has loaded its final UUID, Brain and inventory. */
public final class VillagerConversionManager {
    private VillagerConversionManager() {}

    public static void loaded(AINPCEntity agent, ServerLevel level) {
        agent.loadFromDisk();
        refreshAnchors(agent, level);
        if (!agent.hasNpcData()) {
            String name = agent.getCustomName() == null || agent.getCustomName().getString().isBlank()
                ? generatedName(agent.getUUID()) : agent.getCustomName().getString();
            Profession profession = mapProfession(agent);
            agent.setNpcData(new NPCData(name, profession.name(), traitsFor(profession, agent.getUUID()),
                null, null, profession.availableGoals()));
        }
        if (agent.getCustomName() == null) agent.setCustomName(Component.literal(agent.getNpcName()));
        agent.addTag(AINPCEntity.AGENT_TAG);
        agent.startTrackingAgent();
    }

    static void refreshAnchors(AINPCEntity agent, ServerLevel level) {
        agent.setHomePos(memoryPosition(agent, MemoryModuleType.HOME, level, agent.getHomePos()));
        agent.setWorkplacePos(memoryPosition(agent, MemoryModuleType.JOB_SITE, level, agent.getWorkplacePos()));
    }

    private static net.minecraft.core.BlockPos memoryPosition(
        Villager villager, MemoryModuleType<GlobalPos> memory, ServerLevel level,
        net.minecraft.core.BlockPos fallback) {
        return villager.getBrain().getMemory(memory)
            .filter(global -> global.dimension().equals(level.dimension()))
            .map(GlobalPos::pos)
            .orElse(fallback != null ? fallback : villager.blockPosition());
    }

    static Profession mapProfession(Villager villager) {
        String key = villager.getVillagerData().profession().unwrapKey()
            .map(resource -> resource.identifier().getPath())
            .orElse("none").toLowerCase(Locale.ROOT);
        return switch (key) {
            case "farmer" -> Profession.FARMER;
            case "librarian" -> Profession.LIBRARIAN;
            case "cartographer" -> Profession.EXPLORER;
            case "toolsmith", "weaponsmith", "armorer" -> Profession.BLACKSMITH;
            case "none", "nitwit" -> Profession.NONE;
            default -> Profession.MERCHANT;
        };
    }

    private static List<String> traitsFor(Profession profession, UUID uuid) {
        List<String> traits = new ArrayList<>(switch (profession) {
            case FARMER -> List.of("patient", "hardworking");
            case LIBRARIAN -> List.of("curious", "thoughtful");
            case EXPLORER -> List.of("observant", "restless");
            case BLACKSMITH -> List.of("practical", "careful");
            case MERCHANT -> List.of("sociable", "opportunistic");
            default -> List.of("friendly");
        });
        String[] personalities = {
            "cautious", "generous", "ambitious", "stubborn", "gentle", "witty", "loyal"
        };
        traits.add(personalities[Math.floorMod(uuid.hashCode(), personalities.length)]);
        return List.copyOf(traits);
    }

    private static String generatedName(UUID uuid) {
        String[] firstNames = {
            "Ada", "Bram", "Cora", "Dorian", "Elin", "Fenn", "Greta", "Hale",
            "Iris", "Jonas", "Kira", "Luca", "Mara", "Niko", "Orla", "Perrin"
        };
        return firstNames[Math.floorMod(uuid.hashCode(), firstNames.length)]
            + " " + uuid.toString().substring(0, 4);
    }
}
