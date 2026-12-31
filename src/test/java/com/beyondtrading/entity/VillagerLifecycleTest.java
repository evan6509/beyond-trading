package com.beyondtrading.entity;

import com.beyondtrading.npc.brain.NPCBrain;
import com.beyondtrading.npc.data.NPCData;
import com.beyondtrading.npc.data.NPCNeeds;
import com.beyondtrading.npc.data.Profession;
import com.beyondtrading.npc.data.Relationship;
import com.beyondtrading.npc.schedule.NPCScheduler;
import com.google.gson.JsonParser;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.ResetProfession;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.util.RandomSource;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VillagerLifecycleTest {
    @TempDir Path root;
    private final UUID id = UUID.randomUUID();
    private final ServerLevel level = mock(ServerLevel.class);
    private Path record;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() throws Exception {
        var server = mock(MinecraftServer.class);
        when(level.getServer()).thenReturn(server);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(root);
        record = root.resolve("beyondtrading/npcdata/" + id + ".json");
        Files.createDirectories(record.getParent());
    }

    // Construct only the agent state. No live game, level, or persistent entity is created.
    private AINPCEntity agent() throws Exception {
        var npc = mock(AINPCEntity.class, CALLS_REAL_METHODS);
        doReturn(level).when(npc).level();
        doReturn(id).when(npc).getUUID();
        doReturn(null).when(npc).getCustomName();
        field(npc, "needs", new NPCNeeds());
        field(npc, "currentGoals", new ArrayList<String>());
        field(npc, "relationships", new ArrayList<Relationship>());
        field(npc, "brain", mock(NPCBrain.class));
        return npc;
    }

    private void field(AINPCEntity npc, String name, Object value) throws Exception {
        var field = AINPCEntity.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(npc, value);
    }

    @Test
    void knownBadRecordsCannotBeOverwrittenByAutosaveOrUnload() throws Exception {
        for (String bad : new String[] {"{", "null", "{}",
                "{\"npcData\":{\"name\":\"A\",\"profession\":\"FARMER\"},\"homeX\":1}",
                "{\"npcData\":{\"name\":\"A\",\"profession\":\"FARMER\"},\"relationships\":[null]}"}) {
            Files.writeString(record, bad);
            var npc = agent();
            assertFalse(npc.hasNpcData());
            npc.setNpcData(NPCData.defaults("Transient"));
            npc.startTrackingAgent();
            npc.saveToDisk();
            npc.stopTrackingAgent();
            assertEquals(bad, Files.readString(record));
        }
    }

    @Test
    void unloadFlushesRecentChangesExactlyOnceAndReloadKeepsNativeRole() throws Exception {
        int before = NPCScheduler.get().getTrackedCount();
        var npc = agent();
        npc.setNpcData(new NPCData("Smith", "BLACKSMITH", java.util.List.of("kind"),
            null, null, Profession.BLACKSMITH.availableGoals()));
        npc.startTrackingAgent();
        npc.getNeeds().setValues(11, 23, 45, 67);
        npc.setHomePos(new BlockPos(1, 2, 3));
        npc.setWorkplacePos(new BlockPos(4, 5, 6));
        npc.remember(14, "New event", 25);
        npc.addOrUpdateRelationship(Relationship.withPlayer("customer", "Evan").withChange(4));
        npc.stopTrackingAgent();
        npc.stopTrackingAgent();
        assertEquals(before, NPCScheduler.get().getTrackedCount());
        verify(npc, times(1)).saveToDisk();
        var restored = agent();
        restored.loadFromDisk();
        assertEquals("Smith", restored.getNpcName());
        assertEquals(Profession.BLACKSMITH, restored.getProfession());
        assertEquals(11, restored.getNeeds().hunger());
        assertEquals(npc.getHomePos(), restored.getHomePos());
        assertEquals(npc.getWorkplacePos(), restored.getWorkplacePos());
        assertEquals(4, restored.getRelationship("customer").familiarity());
        assertEquals("New event", restored.getMemory().getEntries().getFirst().event());
        verify(restored, never()).setVillagerData(any());
        verify(restored, never()).getOffers();
        when(level.dimension()).thenReturn(Level.NETHER);
        var moved = agent();
        moved.loadFromDisk();
        assertNull(moved.getHomePos());
        assertNull(moved.getWorkplacePos());
        assertEquals("Smith", moved.getNpcName());
    }

    @Test
    void nativeTradeCreditsActualCustomerAndAdvancesVanillaUses() throws Exception {
        var npc = mock(AINPCEntity.class);
        var customer = mock(ServerPlayer.class);
        var bystander = mock(ServerPlayer.class);
        var offer = mock(MerchantOffer.class);
        UUID id = UUID.randomUUID();
        when(customer.getUUID()).thenReturn(id);
        when(customer.getScoreboardName()).thenReturn("Customer");
        when(customer.isAlive()).thenReturn(true);
        when(customer.level()).thenReturn(level);
        when(npc.level()).thenReturn(level);
        field(npc, "needs", new NPCNeeds());
        when(npc.getLastPlayerInteracted()).thenReturn(bystander);
        when(npc.getTradingPlayer()).thenReturn(customer);
        doCallRealMethod().when(npc).notifyTrade(offer);
        npc.notifyTrade(offer);
        verify(offer).increaseUses();
        verify(npc).setLastPlayerInteracted(customer);
        verify(npc).addOrUpdateRelationship(argThat(r -> r.targetId().equals(id.toString())
            && r.familiarity() == 5));
        verifyNoInteractions(bystander);
    }

    @Test
    void adoptingEachSmithLeavesItsNativeProfessionAndOffersUntouched() throws Exception {
        for (var key : java.util.List.of(VillagerProfession.ARMORER, VillagerProfession.WEAPONSMITH,
                VillagerProfession.TOOLSMITH)) {
            var npc = agent();
            var data = new VillagerData(BuiltInRegistries.VILLAGER_TYPE.getOrThrow(VillagerData.DEFAULT_TYPE),
                BuiltInRegistries.VILLAGER_PROFESSION.getOrThrow(key), 4);
            doReturn(data).when(npc).getVillagerData();
            doReturn(mock(Brain.class)).when(npc).getBrain();
            doReturn(BlockPos.ZERO).when(npc).blockPosition();
            doReturn(net.minecraft.network.chat.Component.literal("Smith")).when(npc).getCustomName();
            doReturn(true).when(npc).addTag(anyString());
            VillagerConversionManager.loaded(npc, level);
            assertEquals(Profession.BLACKSMITH, npc.getProfession());
            assertSame(data, npc.getVillagerData());
            verify(npc, never()).setVillagerData(any());
            verify(npc, never()).setOffers(any());
            verify(npc, never()).getOffers();
            verify(npc, never()).setCustomName(any());
            npc.stopTrackingAgent();
            Files.delete(record);
        }
    }

    @Test
    void realTradeXpTimerWaitsForTradingToEndAndLevelsUpAfterFortyTicks() throws Exception {
        // Exercise the actual 26.2 reward, timer, and restock implementations against inert collaborators.
        var npc = mock(AINPCEntity.class, call -> switch (call.getMethod().getName()) {
            case "customServerAiStep", "rewardTradeXp", "restock" -> call.callRealMethod();
            default -> RETURNS_DEFAULTS.answer(call);
        });
        var random = Entity.class.getDeclaredField("random");
        random.setAccessible(true);
        random.set(npc, RandomSource.create(1));
        var data = new VillagerData(BuiltInRegistries.VILLAGER_TYPE.getOrThrow(VillagerData.DEFAULT_TYPE),
            BuiltInRegistries.VILLAGER_PROFESSION.getOrThrow(VillagerProfession.ARMORER), 1);
        when(npc.getVillagerData()).thenReturn(data);
        when(npc.level()).thenReturn(level);
        doReturn(mock(Brain.class)).when(npc).getBrain();
        var offer = mock(MerchantOffer.class);
        var offers = new MerchantOffers();
        offers.add(offer);
        when(npc.getOffers()).thenReturn(offers);
        when(offer.getXp()).thenReturn(VillagerData.getMaxXpPerLevel(1));
        var step = Villager.class.getDeclaredMethod("customServerAiStep", ServerLevel.class);
        step.setAccessible(true);
        doCallRealMethod().when(npc).notifyTrade(offer);
        npc.notifyTrade(offer);
        when(npc.isTrading()).thenReturn(true);
        for (int i = 0; i < 5; i++) step.invoke(npc, level);
        when(npc.isTrading()).thenReturn(false);
        for (int i = 0; i < 39; i++) step.invoke(npc, level);
        verify(npc, never()).setVillagerData(any());
        step.invoke(npc, level);
        verify(npc).setVillagerData(data.withLevel(2));
        npc.restock();
        verify(offer).resetUses();
    }

    // Use vanilla Brain, XP and offer storage so ResetProfession really can erase offers.
    private AINPCEntity novice(ResourceKey<VillagerProfession> profession) {
        when(level.registryAccess()).thenReturn(RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        when(level.environmentAttributes()).thenReturn(EnvironmentAttributeSystem.builder().build());
        var npc = new AINPCEntity(EntityTypes.VILLAGER, level);
        npc.setId(1);
        npc.setUUID(id);
        npc.setVillagerData(npc.getVillagerData().withProfession(level.registryAccess(), profession));
        return npc;
    }

    @Test
    void summonedProfessionSurvivesVanillaResetButOrdinaryNovicesStillChangeJobs() {
        var npc = spy(novice(VillagerProfession.NONE));
        npc.initializeSummoned(new NPCData("Merchant", "MERCHANT", java.util.List.of("kind"),
            null, null, Profession.MERCHANT.availableGoals()));
        assertEquals(1, npc.getVillagerXp());
        assertTrue(npc.getVillagerData().profession().is(VillagerProfession.FLETCHER));
        verify(npc).refreshBrain(level);
        assertFalse(ResetProfession.create().tryStart(level, npc, 1L));
        assertTrue(npc.getVillagerData().profession().is(VillagerProfession.FLETCHER));
        // Control case, with the same empty JOB_SITE memory and no prior trade XP.
        npc.setVillagerXp(0);
        assertTrue(ResetProfession.create().tryStart(level, npc, 2L));
        assertTrue(npc.getVillagerData().profession().is(VillagerProfession.NONE));
    }

    private void updateRole(AINPCEntity npc) throws Exception {
        var update = AINPCEntity.class.getDeclaredMethod("updateNaturalRole");
        update.setAccessible(true);
        update.invoke(npc);
    }

    @Test
    void upgradingThomasLocksHisExistingFarmerOffersBeforeTheFirstBrainTick() throws Exception {
        Files.writeString(record, """
            {"npcData":{"name":"Thomas","profession":"FARMER",
              "traits":["Friendly","Cautious","Hardworking"],"homeId":"farmhouse","workplaceId":"farm"},
             "longTermGoalProgress":37}
            """);
        var npc = spy(novice(VillagerProfession.FARMER));
        var offers = new MerchantOffers();
        var offer = mock(MerchantOffer.class);
        offers.add(offer);
        npc.setOffers(offers);
        VillagerConversionManager.loaded(npc, level);
        try {
            assertFalse(ResetProfession.create().tryStart(level, npc, 1L));
            updateRole(npc);
            assertEquals(1, npc.getVillagerXp());
            assertTrue(npc.getVillagerData().profession().is(VillagerProfession.FARMER));
            assertEquals(Profession.FARMER, npc.getProfession());
            assertEquals(37, npc.getLongTermGoalProgress());
            verify(npc, never()).setVillagerData(any());
            verify(npc, never()).getOffers();
            assertSame(offers, npc.getOffers());
            assertSame(offer, npc.getOffers().getFirst());
            verifyNoInteractions(offer);
        } finally {
            npc.stopTrackingAgent();
        }
        var migrated = JsonParser.parseString(Files.readString(record)).getAsJsonObject();
        assertTrue(migrated.get("explicitRole").getAsBoolean());

        // The JSON may have been saved before Minecraft persisted the new XP.
        var restored = novice(VillagerProfession.FARMER);
        restored.loadFromDisk();
        assertEquals(1, restored.getVillagerXp());
        assertFalse(ResetProfession.create().tryStart(level, restored, 2L));
    }

    @Test
    void legacyNamedSummonsKeepTheirRoleWithoutReplacingXpOrAssigningAnotherJob() throws Exception {
        Files.writeString(record, """
            {"npcData":{"name":"Ada","profession":"LIBRARIAN","traits":["friendly"]}}
            """);
        var npc = novice(VillagerProfession.LIBRARIAN);
        npc.setCustomName(Component.literal("Renamed"));
        npc.loadFromDisk();
        assertFalse(ResetProfession.create().tryStart(level, npc, 1L));
        assertEquals(1, npc.getVillagerXp());

        var traded = novice(VillagerProfession.LIBRARIAN);
        traded.setVillagerXp(7);
        traded.loadFromDisk();
        assertEquals(7, traded.getVillagerXp());

        var experienced = novice(VillagerProfession.LIBRARIAN);
        experienced.setVillagerData(experienced.getVillagerData().withLevel(2));
        experienced.loadFromDisk();
        assertEquals(0, experienced.getVillagerXp());

        var differentJob = spy(novice(VillagerProfession.ARMORER));
        differentJob.loadFromDisk();
        updateRole(differentJob);
        assertEquals(Profession.LIBRARIAN, differentJob.getProfession());
        assertEquals(0, differentJob.getVillagerXp());
        verify(differentJob, never()).setVillagerData(any());
    }

    @Test
    void legacyAdoptionsAndExplicitlyNaturalNovicesStillLoseUnclaimedJobs() throws Exception {
        for (String saved : new String[] {
                """
                {"npcData":{"name":"Thomas","profession":"FARMER","traits":["patient","hardworking","loyal"]}}
                """,
                """
                {"npcData":{"name":"Thomas","profession":"FARMER"}}
                """,
                """
                {"explicitRole":false,"npcData":{"name":"Thomas","profession":"FARMER","traits":["friendly"]}}
                """}) {
            Files.writeString(record, saved);
            var npc = novice(VillagerProfession.FARMER);
            npc.loadFromDisk();
            assertEquals(0, npc.getVillagerXp());
            assertTrue(ResetProfession.create().tryStart(level, npc, 1L));
            updateRole(npc);
            assertEquals(Profession.NONE, npc.getProfession());
        }
    }

    @Test
    void legacyNaturalMerchantCanLoseItsJobBeforeTheAgentRecordCatchesUp() throws Exception {
        Files.writeString(record, """
            {"npcData":{"name":"Bram","profession":"MERCHANT","traits":["sociable","opportunistic","witty"]}}
            """);
        var npc = novice(VillagerProfession.NONE);
        npc.loadFromDisk();
        updateRole(npc);
        assertEquals(Profession.NONE, npc.getProfession());
        assertEquals(0, npc.getVillagerXp());
        npc.saveToDisk();
        var saved = JsonParser.parseString(Files.readString(record)).getAsJsonObject();
        assertFalse(saved.get("explicitRole").getAsBoolean());

        var restored = novice(VillagerProfession.LIBRARIAN);
        restored.loadFromDisk();
        updateRole(restored);
        assertEquals(Profession.LIBRARIAN, restored.getProfession());
        assertEquals(Profession.LIBRARIAN.availableGoals(), restored.getCurrentGoals());
        assertEquals(0, restored.getVillagerXp());
    }

    @Test
    void legacyMerchantWithoutANativeJobKeepsOnlyItsAgentRole() throws Exception {
        for (String saved : new String[] {
                """
                {"npcData":{"name":"Bram","profession":"MERCHANT"}}
                """,
                """
                {"npcData":{"name":"Bram","profession":"MERCHANT","traits":[]}}
                """}) {
            Files.writeString(record, saved);
            var npc = spy(novice(VillagerProfession.NONE));
            npc.loadFromDisk();
            updateRole(npc);
            assertEquals(Profession.MERCHANT, npc.getProfession());
            assertTrue(npc.getVillagerData().profession().is(VillagerProfession.NONE));
            assertEquals(0, npc.getVillagerXp());
            verify(npc, never()).setVillagerData(any());
        }
    }

    @Test
    void currentVisibleNameWinsOverIdentityFileAcrossReloads() throws Exception {
        var npc = agent();
        npc.setNpcData(NPCData.defaults("Original"));
        npc.saveToDisk();
        var restored = agent();
        doReturn(Component.literal("Renamed")).when(restored).getCustomName();
        restored.loadFromDisk();
        assertEquals("Original", restored.getNpcData().name());
        assertEquals("Renamed", restored.getNpcName());
    }
}
