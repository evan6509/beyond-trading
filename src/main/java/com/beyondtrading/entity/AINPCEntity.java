package com.beyondtrading.entity;

import com.beyondtrading.npc.data.AgentText;
import com.beyondtrading.BeyondTradingMod;
import com.beyondtrading.npc.ConversationManager;
import com.beyondtrading.npc.brain.NPCBrain;
import com.beyondtrading.npc.behavior.NPCAction;
import com.beyondtrading.npc.data.AgentFiles;
import com.beyondtrading.npc.data.NPCData;
import com.beyondtrading.npc.data.NPCMemory;
import com.beyondtrading.npc.data.NPCNeeds;
import com.beyondtrading.npc.data.Profession;
import com.beyondtrading.npc.data.Relationship;
import com.beyondtrading.npc.data.GoalProgressPolicy;
import com.beyondtrading.npc.goal.NPCGoal;
import com.beyondtrading.npc.schedule.NPCScheduler;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** A vanilla Villager with an LLM agent layered over its normal game identity. */
public class AINPCEntity extends Villager {
    public static final String AGENT_TAG = "beyondtrading_agent";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private NPCData npcData;
    private BlockPos homePos;
    private BlockPos workplacePos;
    private final List<Relationship> relationships;
    private final List<String> currentGoals;
    private final NPCNeeds needs;
    private String longTermGoal;
    private int longTermGoalProgress;
    private NPCMemory memory;
    private NPCBrain brain;
    private boolean inConversation;
    private long lastMemoryFlush;
    private LivingEntity followTarget;
    private Player lastPlayerInteracted;
    private long lastPlayerInteractionGameTime;
    private String lastAutonomousDecision;
    private String lastActionOutcome;
    private long lastDecisionGameTime;
    private boolean decisionObservedThisSession;
    private boolean dataLoaded;
    private boolean saveBlocked;
    private boolean trackingAgent;
    private boolean explicitRole;

    public AINPCEntity(EntityType<? extends Villager> entityType, Level level) {
        super(entityType, level);
        addTag(AGENT_TAG);
        this.relationships = new ArrayList<>();
        this.currentGoals = new ArrayList<>();
        this.needs = new NPCNeeds();
        this.longTermGoal = "none";
        this.longTermGoalProgress = 0;
        this.inConversation = false;
        this.lastMemoryFlush = 0;
        this.lastAutonomousDecision = "none";
        this.lastActionOutcome = "none";
        this.lastDecisionGameTime = -1;
        this.decisionObservedThisSession = false;
        this.lastPlayerInteractionGameTime = -1;
        this.dataLoaded = false;
    }

    // Inherit Villager.customServerAiStep. It owns trade XP, reputation,
    // job acquisition and workstation restocking as well as the vanilla Brain.
    void startTrackingAgent() {
        trackingAgent = true;
        getNPCBrain();
        NPCScheduler.get().register(this);
        lastMemoryFlush = System.currentTimeMillis() - Math.floorMod(getUUID().hashCode(), 30_000);
    }

    public void stopTrackingAgent() {
        if (!trackingAgent) return;
        trackingAgent = false;
        NPCScheduler.get().unregister(this);
        ConversationManager.get().unload(this);
        if (brain != null) brain.interrupt();
        followTarget = null;
        lastPlayerInteracted = null;
        saveToDisk();
    }

    @Override
    public InteractionResult interact(Player player, InteractionHand hand, Vec3 hitPos) {
        if (hand != InteractionHand.MAIN_HAND) return InteractionResult.PASS;
        // Sneak-right-click keeps the normal Villager trading screen
        // available; ordinary right-click is the LLM conversation affordance.
        if (player.isShiftKeyDown()) {
            if (player instanceof ServerPlayer serverPlayer
                && ConversationManager.get().isEngaged(serverPlayer)) {
                ConversationManager.get().disengage(serverPlayer);
            }
            if (inConversation || isTrading()) return InteractionResult.PASS;
            InteractionResult result = super.interact(player, hand, hitPos);
            if (getTradingPlayer() == player) {
                setLastPlayerInteracted(player);
                getNPCBrain().interrupt();
                clearFollowTarget();
            }
            return result;
        }
        if (level().isClientSide()) return InteractionResult.SUCCESS;
        if (isTrading() || !(player instanceof ServerPlayer speaker)) return InteractionResult.PASS;
        ConversationManager.get().engage(speaker, this);
        return InteractionResult.SUCCESS;
    }

    /** Feed ordinary vanilla-client trades back into the agent's social state. */
    @Override
    public void notifyTrade(MerchantOffer offer) {
        Player customer = getTradingPlayer();
        super.notifyTrade(offer);
        if (!(level() instanceof ServerLevel) || !(customer instanceof ServerPlayer player)
            || !player.isAlive() || player.level() != level()) return;
        setLastPlayerInteracted(player);

        int day = (int) (level().getOverworldClockTime() / 24000);
        remember(day, "Completed a vanilla trade with " + player.getScoreboardName(), 35);
        Relationship current = getRelationship(player.getUUID().toString());
        if (current == null) {
            addOrUpdateRelationship(Relationship.withPlayer(player.getUUID().toString(), player.getScoreboardName())
                .withChange(5));
        } else {
            addOrUpdateRelationship(current.withChange(5));
        }
        needs.onSocialInteraction();
        advanceLongTermGoal(5);
        saveToDisk();
    }

    @Override
    public void onRemoval(Entity.RemovalReason reason) {
        stopTrackingAgent();
        super.onRemoval(reason);
    }

    @Override
    public void aiStep() {
        super.aiStep();
        if (!(level() instanceof ServerLevel level) || !trackingAgent || !isAlive()) return;
        if (tickCount % 20 == 0) {
            VillagerConversionManager.refreshAnchors(this, level);
            updateNaturalRole();
        }
        // Only advance custom work on vanilla entity ticks, never in inactive chunks.
        if (isNoAi() || isBaby() || isPassenger() || isTrading()) {
            if (brain != null) brain.cancelDecision();
            return;
        }
        needs.tick(this);
        getNPCBrain().tick();

        if (!hasRecentPlayerInteraction()) lastPlayerInteracted = null;
        if (followTarget != null && (!isFollowTargetValid() || isSleeping())) {
            clearFollowTarget();
        } else if (followTarget != null && followTarget.isAlive()) {
            if (distanceToSqr(followTarget) > 3.0) {
                getNavigation().moveTo(followTarget, 0.6);
            }
        }

        long now = System.currentTimeMillis();
        if (now - lastMemoryFlush > 30000) {
            // Needs and long-term goals are JSON state as well as memory, so
            // flush the whole agent state on the same cadence.
            saveToDisk();
            lastMemoryFlush = now;
        }
    }

    // ---- Brain / Autonomy ----

    public boolean isAgentReady() {
        return trackingAgent && brain != null && npcData != null && !saveBlocked;
    }

    public NPCBrain getNPCBrain() {
        if (brain == null && level() instanceof ServerLevel) {
            brain = new NPCBrain(this);
        }
        return brain;
    }

    public void setInConversation(boolean inConversation) {
        this.inConversation = inConversation;
        var b = getNPCBrain();
        if (b != null) {
            if (inConversation) b.pause();
            else b.resume();
        }
    }

    public boolean isInConversation() {
        return inConversation;
    }

    public NPCGoal getCurrentGoal() {
        var b = getNPCBrain();
        return b != null ? b.getCurrentGoal() : null;
    }

    // ---- Persistence (file-based JSON, avoids NBT API version issues) ----

    private Path getDataDir() {
        if (!(level() instanceof ServerLevel sl)) return null;
        return sl.getServer().getWorldPath(LevelResource.ROOT)
            .resolve("beyondtrading/npcdata");
    }

    private Path getDataFile() {
        Path dir = getDataDir();
        return dir != null ? dir.resolve(getUUID() + ".json") : null;
    }

    public void loadFromDisk() {
        if (dataLoaded) return;
        dataLoaded = true;

        Path file = getDataFile();
        if (file == null || Files.notExists(file)) return;

        try {
            String json = Files.readString(file);
            NPCSaveData saved = GSON.fromJson(json, NPCSaveData.class);
            if (saved == null) throw new IOException("Empty NPC record");
            saved.validate();
            this.npcData = saved.npcData;
            Profession role = getProfession();
            this.explicitRole = saved.explicitRole != null ? saved.explicitRole : hasLegacySummonRole(role);
            if (explicitRole) protectSummonedProfession(summonedProfession(role));
            // Old files have no dimension. Keep their anchors for backward compatibility.
            if (saved.dimension == null || saved.dimension.equals(level().dimension().identifier().toString())) {
                if (saved.homeX != null) this.homePos = new BlockPos(saved.homeX, saved.homeY, saved.homeZ);
                if (saved.workX != null) this.workplacePos = new BlockPos(saved.workX, saved.workY, saved.workZ);
            }
            if (saved.currentGoals != null) addNormalizedGoals(saved.currentGoals);
            if (saved.relationships != null) this.relationships.addAll(saved.relationships);
            if (saved.longTermGoal != null) {
                String normalizedGoal = normalizeLongTermGoal(saved.longTermGoal);
                if (!normalizedGoal.isBlank()) this.longTermGoal = normalizedGoal;
            }
            if (saved.longTermGoalProgress != null) {
                this.longTermGoalProgress = Math.max(0, Math.min(100, saved.longTermGoalProgress));
            }
            if (saved.lastAutonomousDecision != null) {
                this.lastAutonomousDecision = saved.lastAutonomousDecision;
            }
            if (saved.lastActionOutcome != null) {
                this.lastActionOutcome = saved.lastActionOutcome;
            }
            if (saved.hunger != null && saved.energy != null && saved.safety != null && saved.social != null) {
                needs.setValues(saved.hunger, saved.energy, saved.safety, saved.social);
            }
            if (npcData != null && currentGoals.isEmpty() && npcData.defaultGoals() != null) {
                addNormalizedGoals(npcData.defaultGoals());
            }
            if (npcData != null && isPlaceholderLongTermGoal(longTermGoal)) {
                longTermGoal = role.defaultLongTermGoal();
            }
            BeyondTradingMod.LOGGER.debug("Loaded NPC data for {} ({})", getNpcName(), getUUID());
        } catch (Exception e) {
            // Keep the original bytes intact for manual recovery, even on subsequent
            // unload and server-stop saves. An unreadable record is not a new UUID.
            saveBlocked = true;
            BeyondTradingMod.LOGGER.warn("Preserving unreadable NPC record {}. Saving disabled for this agent: {}", file, e.getMessage());
        }
    }

    public void saveToDisk() {
        Path file = getDataFile();
        if (file == null) return;

        // A newly created or naturally restored agent can be saved during
        // shutdown before anything has asked for its identity. Never persist
        // a blank NPC record just because the save happened early.
        NPCData identity = getNpcData();
        if (saveBlocked) {
            flushData();
            return;
        }

        try {
            NPCSaveData saved = new NPCSaveData();
            saved.npcData = identity;
            saved.dimension = level().dimension().identifier().toString();
            saved.explicitRole = explicitRole;
            if (homePos != null) { saved.homeX = homePos.getX(); saved.homeY = homePos.getY(); saved.homeZ = homePos.getZ(); }
            if (workplacePos != null) { saved.workX = workplacePos.getX(); saved.workY = workplacePos.getY(); saved.workZ = workplacePos.getZ(); }
            saved.currentGoals = List.copyOf(this.currentGoals);
            saved.relationships = List.copyOf(this.relationships);
            saved.hunger = needs.hunger();
            saved.energy = needs.energy();
            saved.safety = needs.safety();
            saved.social = needs.social();
            saved.longTermGoal = longTermGoal;
            saved.longTermGoalProgress = longTermGoalProgress;
            saved.lastAutonomousDecision = lastAutonomousDecision;
            saved.lastActionOutcome = lastActionOutcome;

            AgentFiles.replace(file, GSON.toJson(saved));
            BeyondTradingMod.LOGGER.debug("Saved NPC data for {} ({})", getNpcName(), getUUID());
        } catch (IOException e) {
            BeyondTradingMod.LOGGER.warn("Failed to save NPC data for {}: {}", getUUID(), e.getMessage());
        }

        if (memory != null) memory.flush();
    }

    static class NPCSaveData {
        Boolean explicitRole;
        String dimension;

        void validate() throws IOException {
            if (npcData == null || npcData.name() == null || npcData.name().isBlank()
                || npcData.profession() == null || npcData.profession().isBlank()
                || (hunger == null) != (energy == null) || (energy == null) != (safety == null)
                || (safety == null) != (social == null)
                || partial(homeX, homeY, homeZ) || partial(workX, workY, workZ)
                || (relationships != null && relationships.stream().anyMatch(r ->
                    r == null || r.targetId() == null || r.targetName() == null || r.type() == null))
                || (npcData.traits() != null && npcData.traits().stream().anyMatch(java.util.Objects::isNull))) {
                throw new IOException("Incomplete NPC record");
            }
        }

        private static boolean partial(Integer x, Integer y, Integer z) {
            return (x == null) != (y == null) || (x == null) != (z == null);
        }

        NPCData npcData;
        Integer homeX, homeY, homeZ;
        Integer workX, workY, workZ;
        List<String> currentGoals;
        List<Relationship> relationships;
        Integer hunger, energy, safety, social;
        String longTermGoal;
        Integer longTermGoalProgress;
        String lastAutonomousDecision;
        String lastActionOutcome;
    }

    // ---- Memory ----

    public NPCMemory getMemory() {
        if (memory == null && level() instanceof ServerLevel sl) {
            memory = new NPCMemory(getUUID(), sl.getServer().getWorldPath(LevelResource.ROOT));
            lastMemoryFlush = System.currentTimeMillis();
        }
        return memory;
    }

    public void remember(int day, String event, int importance) {
        NPCMemory mem = getMemory();
        if (mem != null) mem.remember(day, event, importance);
    }

    public void flushData() {
        if (memory != null) memory.flush();
    }

    public NPCNeeds getNeeds() {
        return needs;
    }

    public String getLongTermGoal() {
        return longTermGoal;
    }

    public int getLongTermGoalProgress() {
        return longTermGoalProgress;
    }

    public void setLongTermGoal(String goal) {
        if (goal == null || goal.isBlank()) return;
        String normalized = normalizeLongTermGoal(goal);
        if (normalized.isBlank()) return;
        if (normalized.equalsIgnoreCase("none")
            || normalized.equalsIgnoreCase("null")
            || normalized.equalsIgnoreCase("no change")
            || normalized.equalsIgnoreCase("unchanged")
            || NPCAction.parse(normalized).isPresent()) return;
        if (GoalProgressPolicy.meaningfullyDifferent(longTermGoal, normalized)) {
            longTermGoalProgress = 0;
        }
        longTermGoal = AgentText.compact(normalized, 160);
    }

    /** Keep model status annotations out of the durable human-readable goal. */
    private static String normalizeLongTermGoal(String goal) {
        String normalized = goal == null ? "" : goal.replaceAll("\\s+", " ").strip();
        normalized = normalized.replaceAll(
            "(?i)\\s*\\((?:progress|goal progress|status)[^)]*\\)\\s*$", "").strip();
        normalized = normalized.replaceAll(
            "(?i)\\s+progress\\s+\\d+\\s*/\\s*\\d+\\s*$", "").strip();
        return normalized;
    }

    public void advanceLongTermGoal(int amount) {
        longTermGoalProgress = Math.max(0, Math.min(100, longTermGoalProgress + amount));
    }

    // ---- NPC Data ----

    public void setNpcData(NPCData data) {
        this.npcData = data;
        this.dataLoaded = true;
        if (data != null && currentGoals.isEmpty() && data.defaultGoals() != null) {
            addNormalizedGoals(data.defaultGoals());
        }
        if (data != null && isPlaceholderLongTermGoal(longTermGoal)) {
            longTermGoal = Profession.byName(data.profession()).defaultLongTermGoal();
        }
    }

    private void updateNaturalRole() {
        if (explicitRole || npcData == null) return;
        Profession role = VillagerConversionManager.mapProfession(this);
        Profession previous = getProfession();
        if (role == previous) return;
        if (previous.defaultLongTermGoal().equals(longTermGoal)) {
            longTermGoal = role.defaultLongTermGoal();
            longTermGoalProgress = 0;
        }
        npcData = new NPCData(npcData.name(), role.name(), npcData.traits(), npcData.homeId(),
            npcData.workplaceId(), role.availableGoals());
        setCurrentGoals(role.availableGoals());
        if (brain != null) brain.interrupt();
    }

    private boolean hasLegacySummonRole(Profession profession) {
        if (profession == Profession.NONE) return false;
        // The old command saved template location IDs or the single default trait.
        // Adoption generated multiple traits and no location IDs, even for named villagers.
        if (npcData.homeId() != null || npcData.workplaceId() != null
            || List.of("friendly").equals(npcData.traits())) return true;
        // Preserve sparse merchant records. A natural merchant can lose its job
        // before the agent file catches up, but still has its adoption traits.
        return (npcData.traits() == null || npcData.traits().isEmpty())
            && profession == Profession.MERCHANT && VillagerConversionManager.mapProfession(this) == Profession.NONE;
    }

    private static ResourceKey<VillagerProfession> summonedProfession(Profession profession) {
        return switch (profession) {
            case FARMER -> VillagerProfession.FARMER;
            case LIBRARIAN -> VillagerProfession.LIBRARIAN;
            case BLACKSMITH -> VillagerProfession.TOOLSMITH;
            case EXPLORER -> VillagerProfession.CARTOGRAPHER;
            case MERCHANT -> VillagerProfession.FLETCHER;
            case NONE -> VillagerProfession.NONE;
        };
    }

    private void protectSummonedProfession(ResourceKey<VillagerProfession> profession) {
        // Before the first Brain tick, prevent ResetProfession from dropping a novice's
        // offers. Never reassign a saved profession, even if it differs from the AI role.
        if (profession == VillagerProfession.NONE || getVillagerXp() != 0) return;
        var current = getVillagerData();
        if (current.level() == 1 && current.profession().is(profession)) setVillagerXp(1);
    }

    /** Only newly summoned villagers may receive a synthetic vanilla profession. */
    public void initializeSummoned(NPCData data) {
        setNpcData(data);
        explicitRole = true;
        setCustomName(Component.literal(data.name()));
        if (!(level() instanceof ServerLevel serverLevel)) return;
        ResourceKey<VillagerProfession> professionKey = summonedProfession(getProfession());
        if (professionKey == VillagerProfession.NONE) return;
        var professions = serverLevel.registryAccess().lookupOrThrow(Registries.VILLAGER_PROFESSION);
        setVillagerData(getVillagerData().withProfession(professions.getOrThrow(professionKey)));
        protectSummonedProfession(professionKey);
        refreshBrain(serverLevel);
    }

    public NPCData getNpcData() {
        if (!dataLoaded) loadFromDisk();
        if (npcData == null) {
            setNpcData(NPCData.defaults("Villager " + getUUID().toString().substring(0, 4)));
        }
        return npcData;
    }

    /** Used by adoption to distinguish a missing record from a repaired default. */
    public boolean hasNpcData() {
        if (!dataLoaded) loadFromDisk();
        return npcData != null;
    }

    public String getNpcName() {
        Component currentName = getCustomName();
        if (currentName != null) {
            String visible = currentName.getString();
            if (!visible.isBlank()) return visible;
        }
        NPCData d = getNpcData();
        return d != null && d.name() != null && !d.name().isBlank()
            ? d.name() : "Villager " + getUUID().toString().substring(0, 4);
    }

    public void setLastAutonomousDecision(String decision) {
        this.lastAutonomousDecision = decision == null || decision.isBlank()
            ? "none" : decision;
    }

    public String getLastAutonomousDecision() {
        return lastAutonomousDecision;
    }

    /** Mark that this server instance completed an autonomous decision cycle. */
    public void markDecisionObserved() {
        this.lastDecisionGameTime = level().getGameTime();
        this.decisionObservedThisSession = true;
    }

    public boolean hasDecisionThisSession() {
        return decisionObservedThisSession;
    }

    public long getLastDecisionGameTime() {
        return lastDecisionGameTime;
    }

    public void setLastActionOutcome(String outcome) {
        if (outcome == null || outcome.isBlank()) {
            this.lastActionOutcome = "none";
            return;
        }
        this.lastActionOutcome = AgentText.compact(outcome, 240);
    }

    public String getLastActionOutcome() {
        return lastActionOutcome;
    }

    public Profession getProfession() {
        NPCData d = getNpcData();
        if (d == null) return Profession.NONE;
        return Profession.byName(d.profession());
    }

    // ---- Positions ----

    public void setHomePos(BlockPos pos) {
        this.homePos = pos;
    }

    public BlockPos getHomePos() {
        return homePos;
    }

    public void setWorkplacePos(BlockPos pos) {
        this.workplacePos = pos;
    }

    public BlockPos getWorkplacePos() {
        return workplacePos;
    }

    // ---- Goals ----

    public synchronized List<String> getCurrentGoals() {
        return List.copyOf(currentGoals);
    }

    public void setCurrentGoals(List<String> goals) {
        currentGoals.clear();
        addNormalizedGoals(goals);
    }

    private void addNormalizedGoals(List<String> goals) {
        if (goals == null) return;
        for (String goal : goals) {
            String normalized = switch (goal == null ? "" : goal.toUpperCase(Locale.ROOT)) {
                case "TEND_CROPS", "HARVEST", "SMITH", "READ", "ORGANIZE", "CATALOG",
                    "EXPLORE", "MAP", "SCOUT", "STOCK", "BARTER" -> "GO_TO_WORK";
                case "RESTOCK" -> "RESTOCK_MATERIALS";
                default -> goal == null ? null : goal.toUpperCase(Locale.ROOT);
            };
            if (normalized != null && !normalized.isBlank() && !currentGoals.contains(normalized)) {
                currentGoals.add(normalized);
            }
        }
    }

    private static boolean isPlaceholderLongTermGoal(String goal) {
        if (goal == null || goal.isBlank()
            || goal.equalsIgnoreCase("none")
            || goal.equalsIgnoreCase("null")
            || goal.equalsIgnoreCase("no change")
            || goal.equalsIgnoreCase("unchanged")) {
            return true;
        }
        return NPCAction.parse(goal).isPresent();
    }

    // ---- Relationships ----

    public synchronized List<Relationship> getRelationships() {
        return List.copyOf(relationships);
    }

    public synchronized Relationship getRelationship(String targetId) {
        for (Relationship r : relationships) {
            if (r.targetId().equals(targetId)) return r;
        }
        return null;
    }

    public synchronized void addOrUpdateRelationship(Relationship rel) {
        for (int i = 0; i < relationships.size(); i++) {
            if (relationships.get(i).targetId().equals(rel.targetId())) {
                relationships.set(i, rel);
                return;
            }
        }
        relationships.add(rel);
    }

    // ---- Follow / Interact (used by behavior controller) ----

    public void setFollowTarget(LivingEntity target) {
        this.followTarget = target;
    }

    public void clearFollowTarget() {
        this.followTarget = null;
        getNavigation().stop();
    }

    public void setLastPlayerInteracted(Player player) {
        this.lastPlayerInteracted = player;
        this.lastPlayerInteractionGameTime = level().getGameTime();
    }

    public void forgetPlayer(Player player) {
        if (lastPlayerInteracted == player) lastPlayerInteracted = null;
        if (followTarget == player) clearFollowTarget();
    }

    public Player getLastPlayerInteracted() {
        return lastPlayerInteracted;
    }

    /** Player influence lasts for two in-game minutes unless renewed. */
    public Player getRecentPlayerInteracted() {
        return hasRecentPlayerInteraction() ? lastPlayerInteracted : null;
    }

    public boolean hasRecentPlayerInteraction() {
        return lastPlayerInteracted != null
            && lastPlayerInteracted.isAlive() && !lastPlayerInteracted.isRemoved()
            && (!(lastPlayerInteracted instanceof ServerPlayer player) || !player.hasDisconnected())
            && lastPlayerInteracted.level() == level()
            && level().getGameTime() - lastPlayerInteractionGameTime <= 2400;
    }

    private boolean isFollowTargetValid() {
        return followTarget == lastPlayerInteracted && hasRecentPlayerInteraction();
    }
}
