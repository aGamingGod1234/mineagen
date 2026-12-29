package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.agent.AgentDeathSnapshot;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentEntityLocation;
import dev.agaminggod.mineagen.agent.AgentGameMode;
import dev.agaminggod.mineagen.agent.AgentGoal;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.agent.AgentTransition;
import dev.agaminggod.mineagen.agent.goal.GoalEvidence;
import dev.agaminggod.mineagen.agent.goal.GoalPredicate;
import dev.agaminggod.mineagen.agent.goal.GoalSpec;
import dev.agaminggod.mineagen.agent.goal.GoalStatus;
import dev.agaminggod.mineagen.server.conversation.ConversationAudience;
import dev.agaminggod.mineagen.server.conversation.ConversationEvent;
import dev.agaminggod.mineagen.server.conversation.ConversationKind;
import dev.agaminggod.mineagen.server.conversation.PendingConversationWake;
import dev.agaminggod.mineagen.server.goal.AgentKillLedger;
import dev.agaminggod.mineagen.server.goal.DraftIntent;
import dev.agaminggod.mineagen.server.goal.GoalTranslationConstraint;
import dev.agaminggod.mineagen.server.goal.PendingGoalDraft;
import dev.agaminggod.mineagen.server.goal.SurvivalProgressLedger;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;

/**
 * What a world keeps of its bots. Random lives of several bots, and after every single order: did the world notice that
 * there is something new to save? Now and then the world is closed and opened again through the bytes of the save file,
 * and every bot, order, message, death and count has to be what it was.
 */
public final class SavedBotsVerification {
	private static final int LIVES = 14;
	private static final int ORDERS = 170;
	private static final int KINDS = 44;
	private static final String[] WORDS = { "get", "wood", "\"iron\"", "fight\\the", "dragon", "近くの", "\u00e9p\u00e9e", "\uD83D\uDC09",
			"\u2028", "<b>&", "100%", "then", "come", "home", "'now'" };
	private static final String[] DIMENSIONS = { "minecraft:overworld", "minecraft:the_nether", "minecraft:the_end" };
	private static final String[] MOBS = { "minecraft:zombie", "minecraft:blaze", "minecraft:ender_dragon" };
	private static final String[] ITEMS = { "minecraft:oak_log", "minecraft:iron_ingot", "minecraft:blaze_rod", "minecraft:ender_eye" };

	private SavedBotsVerification() {
	}

	public static int verify() {
		int checks = 0;
		int[] changed = new int[KINDS];
		int[] refused = new int[KINDS];
		int[] states = new int[AgentLifecycleState.values().length];
		for (int seed = 0; seed < LIVES; seed++) {
			World world = new World(seed, changed, refused, states);
			for (world.step = 0; world.step < ORDERS; world.step++) {
				world.order();
				if (world.random.nextInt(9) == 0) world.closeAndOpen();
			}
			world.closeAndOpen();
			world.creditDragons();
			checks += world.checks;
		}
		List<String> never = new ArrayList<>();
		for (int kind = 0; kind < KINDS; kind++) if (changed[kind] == 0) never.add("kind " + kind + " (refused " + refused[kind] + ")");
		assertEquals(List.of(), never, "every kind of order came up and changed the save");
		for (AgentLifecycleState state : AgentLifecycleState.values()) {
			assertTrue(states[state.ordinal()] > 0, "a world was closed with a bot that was " + state);
		}
		return checks;
	}

	private static final class World {
		private final int seed;
		private final Random random;
		private final int[] changed;
		private final int[] refused;
		private final int[] states;
		private int kind;
		private AgentSavedData data = new AgentSavedData();
		private CompoundTag kept = encode(data);
		private final Map<UUID, AgentSavedData.PendingDragonKill> dragons = new HashMap<>();
		private long now = 1_000L;
		private int step;
		private int checks;
		private String order = "nothing yet";

		private World(int seed, int[] changed, int[] refused, int[] states) {
			this.changed = changed;
			this.refused = refused;
			this.states = states;
			this.seed = seed;
			this.random = new Random(seed * 7_919L + 24L);
		}

		private String at(String text) {
			return text + " (life " + seed + ", order " + step + ": " + order + ")";
		}

		private void order() {
			now += random.nextInt(3) * 50L;
			kind = -1;
			boolean no = false;
			CompoundTag before = kept;
			try {
				List<AgentRecord> bots = data.registry().records();
				if (bots.isEmpty() || bots.size() < 6 && random.nextInt(12) == 0) create();
				else {
					AgentRecord bot = bots.get(random.nextInt(bots.size()));
					order(bot, kind = likely(bot));
				}
			} catch (AgentDomainException exception) {
				no = true;
				if (kind >= 0) refused[kind]++;
			}
			CompoundTag after = encode(data);
			if (!after.equals(before)) {
				if (kind >= 0) changed[kind]++;
				assertTrue(!no, at("a refused order changes nothing in the save"));
				assertTrue(data.isDirty(), at("the world knows it has something new to save"));
			}
			data.setDirty(false);
			kept = after;
			checks++;
		}

		/** Any order, but often the one that comes next in a real game: think, act, finish, go on with the waiting order. */
		private int likely(AgentRecord bot) {
			if (random.nextInt(4) > 0) return random.nextInt(KINDS);
			return switch (bot.state()) {
				case STARTING -> 17;
				case PLANNING -> 18;
				case ACTING -> random.nextBoolean() ? 19 : 20;
				case COMPLETED -> bot.queuedGoals().isEmpty() ? 9 : random.nextInt(3) == 0 ? 22 : 21;
				default -> random.nextInt(KINDS);
			};
		}

		private void create() {
			order = "create";
			// Bots are listed by when they were made: no two at once, so that the same life is played every time.
			now++;
			boolean claude = random.nextBoolean();
			Optional<String> name = random.nextBoolean() ? Optional.of("Bot" + random.nextInt(4)) : Optional.empty();
			AgentRecord made = data.registry().create(claude ? "claude" : "codex", claude ? "opus" : "gpt-6.1-sol",
					random.nextBoolean() ? "low" : "high", claude || random.nextBoolean() ? "priority" : "default", name,
					pick(AgentGameMode.values()), now);
			assertTrue(data.registry().records().contains(made), at("a new bot is in the world"));
		}

		private void order(AgentRecord bot, int kind) {
			AgentRegistry registry = data.registry();
			AgentId id = bot.agentId();
			long revision = bot.goalRevision();
			Optional<UUID> goalId = bot.currentGoal().map(AgentGoal::goalId);
			order = "kind " + kind + " while " + bot.state();
			switch (kind) {
				case 0, 1 -> registry.attachEntity(id, uuid(), place(), now);
				case 2 -> registry.attachEntity(id, uuid(), now);
				case 3 -> registry.detachEntity(id, now);
				case 4, 5 -> {
					if (bot.entityUuid().isPresent()) registry.updateEntityLocation(id, place(), now);
				}
				case 6 -> registry.setAutomaticProgress(id, random.nextBoolean(), now);
				case 7 -> registry.start(id, words(), now);
				case 8, 9 -> registry.start(id, spec(), now);
				case 10, 11 -> registry.queue(id, spec(), now);
				case 12 -> registry.replace(id, spec(), now);
				case 13, 14 -> registry.steer(id, words(), now);
				case 15 -> registry.stop(id, now);
				case 16 -> registry.resume(id, now);
				case 17 -> registry.beginPlanning(id, now);
				case 18 -> registry.beginAction(id, revision, now);
				case 19 -> registry.actionFinished(id, revision, now);
				case 20 -> registry.satisfyGoal(id, revision, evidence(), now);
				case 21 -> registry.promoteSatisfied(id, now);
				case 22 -> registry.rejectQueuedGoal(id, bot.queuedGoals().isEmpty() ? uuid() : bot.queuedGoals().getFirst().goalId(), words(), now);
				case 23 -> registry.fail(id, words(), now);
				case 24 -> registry.disconnect(id, now);
				case 25, 26 -> registry.die(id, death(), now);
				case 27, 28 -> keepGoingAfterDeath(bot);
				case 29 -> registry.respawn(id, uuid(), now);
				case 30 -> registry.respawnAtomically(id, uuid(), place(), now, half());
				case 31 -> registry.startAtomically(id, spec(), now, half());
				case 32 -> {
					if (random.nextInt(3) == 0) registry.remove(id);
				}
				case 33 -> registry.rearmAfterCoordinatorRecovery(id.value(), revision, now);
				case 34, 35 -> draft(bot);
				case 36 -> {
					List<PendingGoalDraft> drafts = data.goalDrafts();
					if (drafts.isEmpty()) data.clearGoalDrafts(id);
					else if (random.nextInt(4) == 0) data.clearGoalDrafts(drafts.getFirst().agentId());
					else if (random.nextBoolean()) assertTrue(data.removeGoalDraft(drafts.getFirst().draftId()), at("an open question is removed"));
					else data.updateGoalDraftProposal(drafts.getLast().draftId(), drafts.getLast().agentId(), predicate(0));
				}
				case 37, 38 -> message(bot);
				case 39 -> {
					Optional<PendingConversationWake> wake = data.conversationWake(id);
					if (wake.isEmpty()) return;
					if (random.nextInt(4) == 0) data.clearConversationWake(id);
					else if (random.nextInt(3) == 0) registry.rearmConversationWake(id, revision, goalId.orElse(uuid()), now);
					else assertTrue(data.acknowledgeConversationWake(wake.get().transactionId(), id, wake.get().goalRevision()), at("a message is acknowledged"));
				}
				case 40 -> data.killLedger().record(id, pick(MOBS), now);
				case 41 -> counts();
				case 42 -> {
					goalId.ifPresent(goal -> data.operatorConfirmations().confirm(goal));
					if (random.nextInt(3) == 0) data.operatorConfirmations().retainGoals(goals());
				}
				default -> dragon(bot);
			}
		}

		/** A dead bot goes on with its order after respawning only when it was told so for the order it still has. */
		private void keepGoingAfterDeath(AgentRecord bot) {
			long asked = random.nextInt(4) == 0 ? bot.goalRevision() + 1L : bot.goalRevision();
			boolean open = bot.currentGoal().isPresent() && bot.currentGoal().get().status() != GoalStatus.SATISFIED
					&& bot.currentGoal().get().status() != GoalStatus.CANCELLED;
			boolean expected = bot.state() == AgentLifecycleState.DEAD && asked == bot.goalRevision() && !bot.resumeAfterRespawn() && open;
			assertEquals(expected, data.registry().persistRespawnContinuation(bot.agentId(), asked, now), at("going on after a death"));
			assertEquals(expected || bot.resumeAfterRespawn(), data.registry().require(bot.agentId()).resumeAfterRespawn(), at("going on is kept"));
		}

		/** Commits and then sometimes fails, as a lost connection does: the bot has to be as it was before the order. */
		private BiConsumer<AgentTransition, Runnable> half() {
			int way = random.nextInt(4);
			return (transition, commit) -> {
				if (way == 0) throw new AgentDomainException("LOST", "before the commit");
				commit.run();
				if (way == 1) throw new AgentDomainException("LOST", "after the commit");
			};
		}

		private void draft(AgentRecord bot) {
			boolean open = bot.currentGoal().isPresent() && bot.currentGoal().get().status() != GoalStatus.SATISFIED
					&& bot.currentGoal().get().status() != GoalStatus.CANCELLED;
			GoalTranslationConstraint constraint = random.nextBoolean() ? GoalTranslationConstraint.none() : new GoalTranslationConstraint(
					List.of(new GoalTranslationConstraint.KillClause(List.of(
							new GoalTranslationConstraint.KillAlternative(List.of(MOBS[0], MOBS[1]), 1 + random.nextInt(3))))),
					List.of(new GoalTranslationConstraint.ItemClause(List.of(
							new GoalTranslationConstraint.ItemAlternative(List.of(ITEMS[1], ITEMS[2]), 1 + random.nextInt(9))))),
					List.of(new GoalPredicate.SurviveDuration(1L + random.nextInt(500))));
			data.stageGoalDraft(new PendingGoalDraft(uuid(), bot.agentId(), new UUID(0L, random.nextInt(2)), words(), pick(DIMENSIONS),
					random.nextBoolean() ? List.of() : List.of(ITEMS), constraint,
					random.nextBoolean() ? Optional.empty() : Optional.of(predicate(0)), pick(DraftIntent.values()), random.nextInt(9_000),
					bot.goalRevision(), open ? Optional.of(bot.currentGoal().get().goalId()) : Optional.empty()));
		}

		/** As a chat message that gives the bot a new order: message and order go in together or not at all. */
		private void message(AgentRecord bot) {
			AgentRegistry registry = data.registry();
			ConversationEvent event = new ConversationEvent(bot.agentId(), "player-" + random.nextInt(9), bot.agentId().toString(),
					pick(ConversationAudience.values()), pick(ConversationKind.values()), words(), bot.goalRevision(), now, random.nextInt(99),
					pick(DIMENSIONS), random.nextBoolean() ? "" : "Somebody", random.nextBoolean());
			PendingConversationWake[] staged = { null };
			PendingConversationWake[] previous = { null };
			BiConsumer<AgentTransition, Runnable> publish = half();
			BiConsumer<AgentTransition, Runnable> barrier = (transition, commit) -> {
				PendingConversationWake wake = PendingConversationWake.create(event, transition);
				previous[0] = data.stageConversationWakeReplacingPrior(wake).orElse(null);
				staged[0] = wake;
				assertEquals(Optional.of(wake), data.conversationWake(bot.agentId()), at("the newest message is the one kept"));
				assertTrue(data.isDirty(), at("a message is saved before it is sent"));
				publish.accept(transition, commit);
			};
			try {
				if (bot.state().isActive() || bot.state() == AgentLifecycleState.PAUSED) registry.replaceAtomically(bot.agentId(), spec(), now, barrier);
				else registry.startAtomically(bot.agentId(), spec(), now, barrier);
			} catch (AgentDomainException exception) {
				if (staged[0] != null) data.rollbackConversationWake(staged[0].transactionId());
				if (previous[0] != null) data.stageConversationWake(previous[0]);
				if (previous[0] == null || data.conversationWakes().size() == 1) throw exception;
			}
		}

		private void counts() {
			ArrayList<AgentKillLedger.KillProgressRequirement> kills = new ArrayList<>();
			ArrayList<AgentKillLedger.GoalActivation> active = new ArrayList<>();
			ArrayList<SurvivalProgressLedger.Requirement> survive = new ArrayList<>();
			for (AgentRecord bot : data.registry().records()) {
				if (bot.currentGoal().isEmpty() || !bot.state().isActive()) continue;
				AgentGoal goal = bot.currentGoal().get();
				active.add(new AgentKillLedger.GoalActivation(goal.goalId(), bot.agentId(), goal.createdAtEpochMs()));
				kills.add(new AgentKillLedger.KillProgressRequirement(goal.goalId(), bot.agentId(), pick(MOBS), random.nextBoolean(),
						goal.createdAtEpochMs(), 1 + random.nextInt(4)));
				survive.add(new SurvivalProgressLedger.Requirement(goal.goalId(), bot.agentId(), "root", 5L));
			}
			switch (random.nextInt(4)) {
				case 0 -> data.killLedger().synchronizeProgress(kills, active);
				case 1 -> data.survivalProgress().synchronizeProgress(survive);
				case 2 -> data.survivalProgress().retainGoals(goals());
				default -> survive.forEach(need -> data.survivalProgress().observe(need, random.nextInt(5) > 0, step));
			}
		}

		private Set<UUID> goals() {
			return data.registry().records().stream().flatMap(bot -> bot.currentGoal().stream()).map(AgentGoal::goalId).collect(Collectors.toSet());
		}

		private void dragon(AgentRecord bot) {
			if (bot.currentGoal().isEmpty()) return;
			dragons.values().removeIf(kill -> !stillFor(kill));
			AgentSavedData.PendingDragonKill kill = new AgentSavedData.PendingDragonKill(uuid(), pick(DIMENSIONS), bot.agentId(),
					bot.currentGoal().get().goalId());
			dragons.put(kill.dragonId(), kill);
			data.stageDragonKill(kill);
		}

		private boolean stillFor(AgentSavedData.PendingDragonKill kill) {
			return data.registry().records().stream().anyMatch(bot -> bot.agentId().equals(kill.agentId())
					&& bot.currentGoal().isPresent() && bot.currentGoal().get().goalId().equals(kill.goalId()));
		}

		/** Each dying dragon counts once, for the bot that hit it, while that bot still has the same order. */
		private void creditDragons() {
			for (AgentSavedData.PendingDragonKill kill : dragons.values()) {
				Optional<AgentId> expected = stillFor(kill) ? Optional.of(kill.agentId()) : Optional.empty();
				data.setDirty(false);
				assertEquals(expected, data.finishDragonKill(kill.dragonId(), kill.dimension(), true), at("the dragon counts for its bot"));
				if (expected.isPresent()) assertTrue(data.isDirty(), at("a counted dragon is saved, or it counts again after a restart"));
				assertEquals(Optional.empty(), data.finishDragonKill(kill.dragonId(), kill.dimension(), true), at("a dragon counts once"));
				checks += 2;
			}
		}

		private void closeAndOpen() {
			order = "close the world and open it again";
			AgentSavedData closed = data;
			long opening = System.currentTimeMillis();
			AgentSavedData opened = open(kept);
			List<AgentRecord> before = closed.registry().records();
			List<AgentRecord> after = opened.registry().records();
			assertEquals(before.stream().map(AgentRecord::agentId).toList(), after.stream().map(AgentRecord::agentId).toList(), at("every bot is back"));
			for (AgentRecord bot : before) {
				boolean message = closed.conversationWakes().stream().anyMatch(wake -> wake.event().agentId().equals(bot.agentId()) && waiting(closed, wake));
				sameBot(bot, opened.registry().require(bot.agentId()), message, opening);
			}
			assertEquals(closed.goalDrafts().stream().filter(draft -> asked(closed, draft)).toList(), opened.goalDrafts(), at("open questions are back"));
			assertEquals(closed.conversationWakes().stream().filter(wake -> waiting(closed, wake)).toList(), opened.conversationWakes(), at("unread messages are back"));
			assertEquals(closed.killLedger().snapshot(), opened.killLedger().snapshot(), at("kills are back"));
			assertEquals(closed.survivalProgress().snapshot(), opened.survivalProgress().snapshot(), at("time survived is back"));
			assertEquals(closed.operatorConfirmations().snapshot(), opened.operatorConfirmations().snapshot(), at("confirmed orders are back"));
			CompoundTag again = encode(opened);
			if (!again.equals(kept)) assertTrue(opened.isDirty(), at("what opening the world changed is saved"));
			opened.setDirty(false);
			data = opened;
			kept = again;
			checks += 7 + before.size();
		}

		private void sameBot(AgentRecord before, AgentRecord after, boolean message, long opening) {
			AgentLifecycleState state = before.state();
			states[state.ordinal()]++;
			boolean busy = state == AgentLifecycleState.PLANNING || state == AgentLifecycleState.ACTING || state == AgentLifecycleState.DISCONNECTED
					|| state == AgentLifecycleState.STARTING && message;
			if (!busy) {
				assertEquals(before, after, at("a bot at rest or about to start is exactly as it was"));
				return;
			}
			assertTrue(after.updatedAtEpochMs() >= opening, at("a working bot starts again now"));
			assertEquals(new AgentRecord(before.schemaVersion(), before.agentId(), before.entityUuid(), before.entityLocation(), before.profile(),
					AgentLifecycleState.STARTING, false, before.currentGoal(), before.goalRevision(), before.queuedGoals(), before.lastSummary(),
					before.inventorySnapshot(), before.automaticProgress(), before.respawnPolicy(), Optional.empty(),
					before.createdAtEpochMs(), after.updatedAtEpochMs(), ""), after, at("a working bot goes on with the same order"));
		}

		private boolean asked(AgentSavedData world, PendingGoalDraft draft) {
			for (AgentRecord bot : world.registry().records()) {
				if (!bot.agentId().equals(draft.agentId()) || bot.goalRevision() != draft.expectedGoalRevision()) continue;
				boolean open = bot.currentGoal().isPresent() && bot.currentGoal().get().status() != GoalStatus.SATISFIED;
				return draft.expectedGoalId().equals(open ? Optional.of(bot.currentGoal().get().goalId()) : Optional.empty());
			}
			return false;
		}

		private boolean waiting(AgentSavedData world, PendingConversationWake wake) {
			for (AgentRecord bot : world.registry().records()) {
				if (!bot.agentId().equals(wake.event().agentId())) continue;
				return bot.goalRevision() == wake.goalRevision() && bot.currentGoal().isPresent()
						&& bot.currentGoal().get().goalId().equals(wake.goal().goalId())
						&& (bot.state().isActive() || bot.state() == AgentLifecycleState.DISCONNECTED);
			}
			return false;
		}

		private AgentSavedData open(CompoundTag saved) {
			try {
				ByteArrayOutputStream file = new ByteArrayOutputStream();
				NbtIo.write(saved, new DataOutputStream(file));
				CompoundTag read = NbtIo.read(new DataInputStream(new ByteArrayInputStream(file.toByteArray())));
				assertEquals(saved, read, at("the save file holds what was saved"));
				return AgentSavedData.TYPE.codec().parse(NbtOps.INSTANCE, read).getOrThrow();
			} catch (IOException | RuntimeException exception) {
				throw new AssertionError(at("the world opens with its bots"), exception);
			}
		}

		private static CompoundTag encode(AgentSavedData data) {
			return (CompoundTag) AgentSavedData.TYPE.codec().encodeStart(NbtOps.INSTANCE, data).getOrThrow();
		}

		private UUID uuid() {
			return new UUID(random.nextLong(), random.nextLong());
		}

		private <T> T pick(T[] values) {
			return values[random.nextInt(values.length)];
		}

		private String words() {
			int count = random.nextInt(40) == 0 ? 500 : 1 + random.nextInt(8);
			StringBuilder text = new StringBuilder("go");
			for (int index = 0; index < count; index++) text.append(' ').append(pick(WORDS));
			return text.toString();
		}

		private GoalSpec spec() {
			return GoalSpec.create(words(), predicate(0), random.nextInt(9_000));
		}

		private GoalPredicate predicate(int depth) {
			return switch (random.nextInt(depth < 2 ? 11 : 9)) {
				case 0 -> new GoalPredicate.InventoryContains(pick(ITEMS), 1 + random.nextInt(64));
				case 1 -> new GoalPredicate.InventoryContainsAny(List.of(ITEMS), 1 + random.nextInt(64));
				case 2 -> new GoalPredicate.InventoryContainsBlock(1 + random.nextInt(64));
				case 3 -> new GoalPredicate.PositionWithin(pick(DIMENSIONS), random.nextInt(900) - 450.5D, random.nextInt(90), random.nextDouble() * 99D,
						1D + random.nextInt(9), 1 + random.nextInt(40));
				case 4 -> new GoalPredicate.AdvancementGranted("minecraft:end/kill_dragon");
				case 5 -> new GoalPredicate.EntityKilledByAgent(pick(MOBS), random.nextBoolean());
				case 6 -> new GoalPredicate.BlockMatches(pick(DIMENSIONS), random.nextInt(900) - 450, random.nextInt(90), -random.nextInt(900),
						"minecraft:chest", random.nextBoolean() ? Map.of() : Map.of("facing", "north", "waterlogged", "false"));
				case 7 -> new GoalPredicate.SurviveDuration(1L + random.nextInt(99_999));
				case 8 -> new GoalPredicate.OperatorConfirmed();
				case 9 -> new GoalPredicate.AllOf(List.of(predicate(depth + 1), new GoalPredicate.OperatorConfirmed()));
				default -> new GoalPredicate.AnyOf(List.of(new GoalPredicate.SurviveDuration(7L), predicate(depth + 1)));
			};
		}

		private GoalEvidence evidence() {
			return new GoalEvidence(random.nextInt(9_000), "DONE", random.nextBoolean() ? List.of() : List.of(
					new GoalEvidence.Fact("inventory", random.nextBoolean(), "3 " + pick(ITEMS), random.nextInt(9) + " held")));
		}

		private AgentEntityLocation place() {
			double x = random.nextInt(4_000) - 2_000 + random.nextDouble();
			double y = random.nextInt(300) - 60 + random.nextDouble();
			double z = random.nextInt(4_000) - 2_000 + random.nextDouble();
			int chunkX = (int) Math.floor(x) >> 4;
			int chunkZ = (int) Math.floor(z) >> 4;
			return switch (random.nextInt(4)) {
				case 0 -> new AgentEntityLocation(pick(DIMENSIONS), chunkX, chunkZ);
				case 1 -> new AgentEntityLocation(pick(DIMENSIONS), chunkX, chunkZ, OptionalInt.of((int) Math.floor(y)));
				default -> AgentEntityLocation.exact(pick(DIMENSIONS), chunkX, chunkZ, x, y, z, random.nextFloat() * 360F - 180F, random.nextFloat() * 90F);
			};
		}

		private AgentDeathSnapshot death() {
			boolean bed = random.nextBoolean();
			Optional<AgentDeathSnapshot.Detail> detail = random.nextInt(3) == 0 ? Optional.empty() : Optional.of(new AgentDeathSnapshot.Detail(
					"minecraft:mob_attack", random.nextBoolean() ? Optional.empty() : Optional.of(pick(MOBS)),
					random.nextBoolean() ? Optional.empty() : Optional.of("minecraft:arrow"), random.nextInt(21), random.nextFloat() * 5F, random.nextInt(21)));
			return new AgentDeathSnapshot(words(), pick(DIMENSIONS), random.nextInt(900) - 450.25D, random.nextInt(90), random.nextInt(900) + 0.5D,
					bed ? Optional.of(pick(DIMENSIONS)) : Optional.empty(), bed ? Optional.of(random.nextInt(99) + 0.5D) : Optional.empty(),
					bed ? Optional.of(random.nextInt(99) + 0.0D) : Optional.empty(), bed ? Optional.of(random.nextInt(99) - 0.5D) : Optional.empty(),
					bed ? Optional.of(random.nextFloat() * 90F) : Optional.empty(), bed ? Optional.of(random.nextFloat() * 90F) : Optional.empty(),
					bed ? Optional.of(random.nextBoolean()) : Optional.empty(), pick(new String[] { "survival", "creative", "adventure", "spectator" }),
					now, random.nextBoolean() ? OptionalInt.empty() : OptionalInt.of(random.nextInt(999)), detail);
		}
	}
}
