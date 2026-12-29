package dev.agaminggod.mineagen.agent;

import dev.agaminggod.mineagen.agent.goal.GoalEvidence;
import dev.agaminggod.mineagen.agent.goal.GoalStatus;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class AgentLifecycleVerification {
    private static final long TIME = 1_800_000_000_000L;
    private static final AgentId ID = AgentId.parse("00000000-0000-4000-8000-000000000013");
    private static final UUID BODY = UUID.fromString("00000000-0000-4000-8000-000000000014");
    private static final AgentDeathSnapshot DEATH = new AgentDeathSnapshot(
            "fall", "minecraft:the_end", 240.5, 42, -170.5,
            Optional.of("minecraft:the_nether"), Optional.of(830.5), Optional.of(72.0), Optional.of(-400.5),
            Optional.of(37.5f), Optional.of(-12.25f), Optional.of(true), "spectator", TIME + 3);

    private AgentLifecycleVerification() {}

    public static void main(String[] args) {
        System.out.println("AgentLifecycleVerification passed " + verify() + " assertions");
    }

    public static int verify() {
        int assertions = 0;
        AgentRecord initial = AgentRecord.create(ID,
                new AgentProfile("codex", "gpt-6-astra", "high", Optional.empty(), 0), TIME);
        AgentRecord live = AgentLifecycleReducer.start(initial, "Find diamonds", TIME + 1).after();
        live = AgentLifecycleReducer.queue(live, "Return to base", 10, TIME + 2).after();
        AgentRecord dead = AgentLifecycleReducer.die(live, DEATH, TIME + 4).after();
        for (boolean steer : new boolean[]{false, true}) {
            AgentRegistry registry = reload(dead);
            AgentTransition change = steer ? registry.steer(ID, "Use the safe tunnel", TIME + 11)
                    : registry.stop(ID, TIME + 11);
            AgentRecord after = registry.require(ID);
            require(after.state() == AgentLifecycleState.DEAD, "Control must preserve physical DEAD"); assertions++;
            require(after.deathSnapshot().orElseThrow().equals(DEATH), "Exact respawn facts must survive"); assertions++;
            require(after.entityUuid().isEmpty() && after.entityLocation().isEmpty(), "Control cannot invent a body"); assertions++;
            require(after.resumeAfterRespawn() == steer, "Control updates continuation intent"); assertions++;
            require(after.goalRevision() == dead.goalRevision() + 1, "Control fences old revision"); assertions++;
            require(after.currentGoal().orElseThrow().goalId().equals(dead.currentGoal().orElseThrow().goalId()), "Same goal"); assertions++;
            require(after.queuedGoals().equals(dead.queuedGoals()), "Queue survives"); assertions++;
            require(change.cancelAction() && change.interruptPlanner(), "Pending actions are cancelled"); assertions++;
            require(reload(after).require(ID).equals(after), "Controlled death survives fresh persistence"); assertions++;
            if (steer) {
                require(after.currentGoal().orElseThrow().steeringInstructions().equals(List.of("Use the safe tunnel")), "Steering retained"); assertions++;
            }
            expect("FIXTURE_PUBLICATION_FAILURE", () -> registry.respawnAtomically(ID, BODY, TIME + 12,
                    (transition, commit) -> { commit.run(); throw new AgentDomainException("FIXTURE_PUBLICATION_FAILURE", "fixture"); })); assertions++;
            require(registry.require(ID).equals(after), "Failed respawn restores revised intent and exact death facts"); assertions++;
            AgentRecord respawned = registry.respawnAtomically(ID, BODY, TIME + 13,
                    (transition, commit) -> commit.run()).after();
            require(respawned.state() == (steer ? AgentLifecycleState.STARTING : AgentLifecycleState.PAUSED), "Respawn applies control intent"); assertions++;
            require(respawned.deathSnapshot().isEmpty() && !respawned.resumeAfterRespawn(), "Committed respawn clears death facts"); assertions++;
            require(respawned.entityUuid().orElseThrow().equals(BODY), "Committed respawn attaches body"); assertions++;
        }
        AgentRecord paused = AgentLifecycleReducer.stop(live, TIME + 5).after();
        require(paused.state() == AgentLifecycleState.PAUSED, "Live stop unchanged"); assertions++;
        require(AgentLifecycleReducer.steer(paused, "Stay safe", TIME + 6).after().state() == AgentLifecycleState.STARTING, "Live steer unchanged"); assertions++;
        AgentRecord pausedDead = AgentLifecycleReducer.die(paused, DEATH, TIME + 6).after();
        require(!pausedDead.resumeAfterRespawn(), "Stop before death remains paused"); assertions++;
        AgentRecord steeredDead = AgentLifecycleReducer.steer(pausedDead, "Use tunnel", TIME + 7).after();
        require(steeredDead.resumeAfterRespawn(), "Steer re-arms paused dead goal"); assertions++;
        require(!AgentLifecycleReducer.stop(steeredDead, TIME + 8).after().resumeAfterRespawn(), "Later stop overrides continuation"); assertions++;
        for (GoalStatus status : List.of(GoalStatus.SATISFIED, GoalStatus.CANCELLED)) {
            Optional<GoalEvidence> evidence = status == GoalStatus.SATISFIED
                    ? Optional.of(new GoalEvidence(4L, "fixture", List.of(new GoalEvidence.Fact("operator_confirmed", true, "yes", "yes"))))
                    : Optional.empty();
            AgentGoal goal = dead.currentGoal().orElseThrow().withStatus(status, evidence, TIME + 5);
            AgentRegistry registry = reload(dead.withLifecycle(AgentLifecycleState.DEAD, Optional.of(goal), dead.goalRevision(), dead.queuedGoals(), TIME + 6, ""));
            AgentRecord before = registry.require(ID);
            expect("TERMINAL_GOAL", () -> registry.stop(ID, TIME + 11)); assertions++;
            expect("TERMINAL_GOAL", () -> registry.steer(ID, "Wait", TIME + 11)); assertions++;
            require(registry.require(ID).equals(before), "Terminal rejection is unchanged"); assertions++;
        }
        assertions += clockSetBack(live);
        longDeathMessage(live); assertions++;
        AgentRegistry empty = reload(AgentLifecycleReducer.die(initial, DEATH, TIME + 4).after());
        expect("NO_CURRENT_GOAL", () -> empty.stop(ID, TIME + 11)); assertions++;
        expect("NO_CURRENT_GOAL", () -> empty.steer(ID, "Wait", TIME + 11)); assertions++;
        return assertions;
    }

    private static AgentRegistry reload(AgentRecord record) {
        AgentRegistrySnapshotCodec codec = new AgentRegistrySnapshotCodec();
        AgentRegistry.Snapshot snapshot = new AgentRegistry.Snapshot(AgentConstants.SCHEMA_VERSION,
                AgentConstants.DEFAULT_AGENT_LIMIT, AgentConstants.DEFAULT_QUEUE_LIMIT, List.of(record));
        return AgentRegistry.restore(codec.decode(codec.encode(snapshot)), () -> {}, transition -> {}, TIME + 10);
    }

    /** A computer corrects its clock back by hours: nothing a bot does or has saved may be refused over it. */
    private static int clockSetBack(AgentRecord live) {
        long earlier = TIME - 8L * 3_600_000L;
        AgentEntityLocation walked = AgentEntityLocation.exact("minecraft:overworld", 1, 1, 20.5D, 64.0D, 20.5D, 0.0F, 0.0F);
        AgentRegistry registry = reload(live);
        registry.attachEntity(ID, BODY, AgentEntityLocation.exact("minecraft:overworld", 0, 0, 8.5D, 64.0D, 8.5D, 0.0F, 0.0F), TIME + 11);
        registry.updateEntityLocation(ID, walked, earlier);
        require(registry.require(ID).entityLocation().equals(Optional.of(walked)), "The body's place is kept");
        registry.steer(ID, "Mind the lava", earlier + 1);
        registry.satisfyGoal(ID, registry.require(ID).goalRevision(),
                new GoalEvidence(4L, "fixture", List.of(new GoalEvidence.Fact("operator_confirmed", true, "yes", "yes"))), earlier + 2);
        registry.promoteSatisfied(ID, earlier + 3);
        AgentRecord promoted = registry.require(ID);
        require(promoted.currentGoal().orElseThrow().prompt().equals("Return to base"), "The waiting order starts");
        require(promoted.updatedAtEpochMs() == TIME + 11, "An older clock cannot undo the last update");
        AgentGoal order = promoted.currentGoal().orElseThrow();
        require(order.createdAtEpochMs() == TIME + 2 && order.updatedAtEpochMs() == TIME + 2,
                "The order cannot start before it was queued");
        AgentRegistrySnapshotCodec codec = new AgentRegistrySnapshotCodec();
        AgentRegistry opened = AgentRegistry.restore(codec.decode(codec.encode(registry.snapshot())), () -> {}, transition -> {}, earlier + 4);
        require(opened.require(ID).currentGoal().equals(promoted.currentGoal()), "The world opens with the bot and its order");
        AgentRecord plan = opened.beginPlanning(ID, earlier + 5).after();
        require(plan.state() == AgentLifecycleState.PLANNING && plan.updatedAtEpochMs() == TIME + 11,
                "The restored bot can plan without moving its timestamp back");
        expect("STALE_REVISION", () -> opened.beginAction(ID, plan.goalRevision() - 1, earlier + 6));
        AgentRecord acting = opened.beginAction(ID, plan.goalRevision(), earlier + 6).after();
        require(acting.state() == AgentLifecycleState.ACTING && acting.updatedAtEpochMs() == TIME + 11,
                "A first action can start under the corrected clock");
        AgentRecord finished = opened.actionFinished(ID, plan.goalRevision(), earlier + 7).after();
        require(finished.state() == AgentLifecycleState.STARTING && finished.updatedAtEpochMs() == TIME + 11,
                "The action finishes with the saved order still ready");
        AgentRecord next = opened.beginPlanning(ID, TIME + 12).after();
        require(next.state() == AgentLifecycleState.PLANNING && next.updatedAtEpochMs() == TIME + 12,
                "The timestamp advances again when the clock catches up");
        opened.die(ID, DEATH, earlier + 8);
        require(opened.require(ID).state() == AgentLifecycleState.DEAD, "A death is recorded");
        for (AgentLifecycleState saved : List.of(AgentLifecycleState.STARTING, AgentLifecycleState.PLANNING, AgentLifecycleState.ACTING,
                AgentLifecycleState.DISCONNECTED, AgentLifecycleState.PAUSED)) {
            AgentRecord at = live.withLifecycle(saved, live.currentGoal(), live.goalRevision(), live.queuedGoals(), TIME + 11, "");
            AgentRegistry.Snapshot world = new AgentRegistry.Snapshot(AgentConstants.SCHEMA_VERSION,
                    AgentConstants.DEFAULT_AGENT_LIMIT, AgentConstants.DEFAULT_QUEUE_LIMIT, List.of(at));
            AgentRecord loaded = AgentRegistry.restore(world, () -> {}, transition -> {}, earlier).require(ID);
            require(loaded.currentGoal().equals(live.currentGoal()) && loaded.queuedGoals().equals(live.queuedGoals()),
                    "A bot saved while " + saved + " is loaded with its orders");
        }
        expect("INVALID_AGENT_TIME", () -> live.withAutomaticProgress(false, 0L));
        expect("INVALID_GOAL_TIME", () -> order.activatedAt(-1L));
        return 18;
    }

    /** The record keeps a bounded death message, also when it is loaded from a save. */
    private static void longDeathMessage(AgentRecord live) {
        String said = "Bot died ";
        for (String rest : new String[] {"n".repeat(5_000), "\uD83D\uDC80".repeat(2_500), "n" + "\uD83D\uDC80".repeat(2_500)}) {
            AgentDeathSnapshot death = new AgentDeathSnapshot(said + rest, "minecraft:overworld", 0, 64, 0,
                    Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), TIME + 3);
            String kept = death.cause();
            require(kept.length() <= AgentDeathSnapshot.MAX_CAUSE_LENGTH && kept.startsWith(said) && kept.endsWith("..."),
                    "A long death message must be shortened, not refused");
            require(!Character.isHighSurrogate(kept.charAt(kept.length() - 4)), "Shortening must not split a character");
            AgentRecord loaded = reload(AgentLifecycleReducer.die(live, death, TIME + 4).after()).require(ID);
            require(loaded.deathSnapshot().orElseThrow().equals(death), "A shortened death message must survive a save");
        }
        require(DEATH.cause().equals("fall"), "An ordinary death message must stay as it is");
    }

    private static void expect(String code, Runnable action) {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (AgentDomainException error) { require(code.equals(error.code()), "Unexpected error: " + error.code()); }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
