# Architecture

This page draws out every part of Mineagen and how the parts talk to each other. Start here if you are new to the code. For how far agents get through a full game, and where runs get stuck, read [docs/goal-progress.md](docs/goal-progress.md) and [docs/architecture.md](docs/architecture.md).

## The whole system

Mineagen has two halves that run side by side:

- A **Fabric mod** inside the Minecraft server. It owns the agent's body: a real player that moves, mines, fights and crafts at normal game speed.
- A **Node coordinator**. It owns the agent's mind: it wakes a model, hands it Minecraft tools and memory, and turns tool calls into body actions.

The mod starts the coordinator as a child process. The two talk over one loopback TCP connection, the **bridge**. The model itself is an ordinary CLI you already use, Codex or Claude Code, which the coordinator drives.

```mermaid
flowchart LR
  subgraph GAME["Minecraft server"]
    MOD["Fabric mod<br/>actions, controllers,<br/>perception, reflexes"]
    BODY["Agent body<br/>a real ServerPlayer"]
    MOD <--> BODY
  end
  subgraph CLIENT["Minecraft client"]
    UI["Client UI<br/>control center, live windows,<br/>spectate and takeover"]
  end
  subgraph NODE["Node coordinator"]
    COORD["dynamic-main.mjs<br/>wake loop, tools, memory,<br/>route suggestions"]
  end
  subgraph MODELS["Model providers"]
    CODEX["Codex CLI<br/>app-server"]
    CLAUDE["Claude Code<br/>stream-json"]
  end
  INSTR["In-game agent instructions<br/>coordinator/config/minecraft-agent/"]
  VOICE["Voice add-on<br/>optional"]

  UI <-->|"Minecraft network packets"| MOD
  MOD -->|"starts and supervises"| COORD
  MOD <-->|"bridge: JSON lines over loopback TCP, HMAC"| COORD
  COORD <-->|"dynamic tools"| CODEX
  COORD <-->|"MCP over loopback HTTP"| CLAUDE
  INSTR --> COORD
  VOICE <--> MOD
```

| System | Where it lives |
|---|---|
| Mod runtime | `src/main/java/dev/agaminggod/mineagen/` |
| Client UI | `src/client/java/dev/agaminggod/mineagen/` |
| Bridge | `src/main/java/dev/agaminggod/mineagen/server/bridge/MultiplexedServerBridge.java` and `coordinator/src/protocol-v2.mjs` |
| Coordinator | `coordinator/src/`, started by `coordinator/src/dynamic-main.mjs` |
| In-game agent instructions | `coordinator/config/minecraft-agent/` |
| Minecraft version shims | `src/compat/26.1/`, `src/compat/26.2/`, `src/compat/26.3/` |
| Benchmarks and quality tools | `scripts/quality/`, `coordinator/src/benchmark/`, `scripts/decision-eval/` |
| Publication gate and CI | `scripts/check-public-tree.mjs`, `scripts/hooks/`, `.github/workflows/` |
| Voice add-on | `voice-addon/` |

## The five layers

The code is split by what each part is allowed to decide. Think of how a person plays. The body moves. Quick sense and habit handle a mob or a lava pool without thinking. Slow thought sets the plan and changes it. Mineagen has the same split, plus the plumbing between the parts and a memory that outlasts any one turn.

```mermaid
flowchart TB
  S2["System 2: the model<br/>plans, starts, replaces and ends orders"]
  MEM["Memory and plan<br/>task memory, live task view,<br/>stopped orders"]
  CO["Coordinator: plumbing<br/>when to wake, what to show,<br/>tool dispatch, sessions, retries"]
  S1["Reflexes and System 1<br/>one danger sense, reflex rules,<br/>habits, noticing"]
  BODY["Body<br/>controllers tick by tick,<br/>perception, physical stops"]
  S2 -->|"tool calls"| CO
  CO -->|"wake input"| S2
  MEM --> CO
  S2 -->|"plan and notes"| MEM
  CO -->|"action_command, reflex_update"| BODY
  S1 -->|"pause and hold"| BODY
  S1 -->|"a wake when it cannot answer"| CO
  BODY -->|"observations, results"| CO
  BODY --> S1
```

| Layer | Where it lives | It owns | It may | It must never |
|---|---|---|---|---|
| Body | Mod: `server/runtime/ServerActionExecutor.java`, `server/runtime/controller/`, `server/perception/` | Moving the player tick by tick. Physical facts: water, a cave edge, lava ahead, no route, out of blocks | Stop an order for a physical fact and say which one | Judge mobs, hunger or health on its own threshold, or end an order because of them. For those it holds still and lets the reflexes answer |
| Reflexes and System 1 | Mod: `server/runtime/reflex/`, `server/perception/ThreatPerception.java`. Coordinator: `reflexes.mjs`, `wake-filter.mjs`, `observation-facts.mjs` | The one danger sense (which mob matters at what range, low health, low food). Fast answers: leave lava, retreat, eat, cover. Habits a player runs without thinking. Noticing: ore on the way, a search going nowhere | Pause the body, move it, then give it back. Wake the model when it cannot answer alone | End an order for good, or change the plan |
| Coordinator | `coordinator/src/dynamic-main.mjs`, `native-tool-runtime.mjs`, `wake-input.mjs`, the provider services | Plumbing: when the model wakes, what it is shown, which tools it has, turning a tool call into body work, sessions and retries | Call every layer through its interface | Make a game decision. Cancel the body's order because its own call or the model's call failed |
| System 2 | The model, through the provider CLI | The plan. Starting, replacing, resuming and ending orders | Call any tool | (It is the only layer that may end its own order for good) |
| Memory and plan | `task-memory-store.mjs`, `live-task-view.mjs`, `model-notebook.mjs` | What must survive a turn, a session refresh and a death: the goal, the plan, and any order that was stopped before it finished | Be read by the coordinator when it builds a wake | Decide anything |

**Order ownership.** The model chooses whether to resume an interrupted goal. The coordinator keeps bounded evidence of completed actions and unfinished work. It can offer a reminder after a detour and release one follow-up the model already chose, once the previous result and current world agree. A recovery reminder alone never moves the player. See [How a goal survives a turn](docs/architecture.md#how-a-goal-survives-a-turn) for limits, examples and rollback.

**Where new code goes:**
- A mob range, health level or food level belongs in the danger sense. Do not add one to a controller.
- A habit (rest before a night walk, check the kit before the Nether) is System 1. It does not go inside tool dispatch in `native-tool-runtime.mjs`, where the model cannot see it.
- A new reason to wake the model is a wake-filter or observation-fact rule. Wire it from `dynamic-main.mjs`, but keep the decision itself in its own module.
- `dynamic-main.mjs` (about 5,300 lines) and `native-tool-runtime.mjs` (about 4,900) are already too big. New behaviour goes in its own module.

### Baseline gaps on 20 Dec 2026

These observations describe ten earlier games. The current coordinator handles interrupted work and portal preparation as described above. The counts below predate those changes.

| Gap | What it costs in play |
|---|---|
| The body ends orders for mobs, hunger and health. Travel, build, dig, vein and obsidian casting each have their own mob range (6, 10 or 12 blocks). It should hold instead | 166 body actions ended this way in 10 games, 143 of them for a nearby mob (100 walks, 33 digs) |
| Danger is defined in at least 13 places, with different thresholds (low health is 8 in the controllers and 10 in `CorneredStand`) | The same mob 8 blocks away ends a walk, leaves a build running, and may or may not wake the model. Tuning one place does not move the others |
| A stopped order is not kept anywhere. It is mentioned once, then forgotten, and a death or a session refresh wipes it with the conversation | Of 387 orders cut short, 80 were never picked up again, and about 21 were truly lost. Walk-backs to the drops after a death arrived 3 of 9 times |
| A failed model call cancels the body's running order | Not seen in these games. During a model outage the body would stand still instead of finishing its walk |
| After a respawn the model pressed itself, the next turn does not open with the respawn lead (where the drops lie and which way): the respawn wake waits for the model's own turn to end, and a later routine wake replaces it in the queue. `wake.respawnLead` (off) keeps it | 0 of 17 respawns showed the lead. The death spot itself still reached the model |
| Habits are hidden in tool dispatch: the Nether kit check, portal and descent stock checks, rest-first after a night respawn | The model cannot see why its order turned into something else |

## One agent turn

A turn starts when something happens in the world and ends when the model stops calling tools. The model never touches the game directly: every body action goes through the coordinator and the bridge, and the mod reports back what really happened.

```mermaid
sequenceDiagram
  autonumber
  participant W as World and body
  participant M as Mod
  participant C as Coordinator
  participant P as Model CLI

  W->>M: game state at the end of a tick
  M->>C: observation
  C->>C: wake filter decides whether this is worth a model call
  C->>P: wake input: now header, route suggestion, facts, last result
  P->>C: tool call, for example do_step obtain iron_pickaxe
  C->>M: action_command with action id and goal revision
  loop every server tick
    M->>M: reflexes tick first and may pause the action
    M->>W: controller moves the body
  end
  M->>C: action_progress, then action_result
  C->>P: tool result
  P->>C: next tool call, or the turn ends
  Note over M,C: Danger mid-turn sends an urgent observation
  C-->>P: steer message, at most one every 2 s
```

Two rules hold this loop together. Each agent has at most one model turn and one body action in flight. Every command carries the goal revision and an action id, and both sides refuse work from an old revision.

## Mod runtime

The mod holds two layers: the body, and the reflexes with their danger sense. It runs inside the server tick, so it reacts in 50 ms steps while the model takes seconds to answer.

**Entry points.** `src/main/resources/fabric.mod.json` names `Mineagen.java` (server) and `src/client/java/dev/agaminggod/mineagen/client/MineagenClient.java` (client). `server/AgentServerRuntime.java` hooks the server lifecycle: on start it creates `server/CoordinatorProcessSupervisor.java`, which launches and watches the Node coordinator, and it opens the bridge. `server/AgentManager.java` creates and stores agents.

Java paths in this section are relative to `src/main/java/dev/agaminggod/mineagen/`.

### Actions and controllers

The coordinator asks for work as an **action**. `protocol/ActionType.java` lists every action type, from low-level input (`move_to`, `look_at`, `attack`) to long jobs (`travel_to`, `mine_vein`, `fight_until`, `build_shelter`, `cast_obsidian`, `barter_until`). `server/runtime/ServerActionExecutor.java` turns each one into a running action and ticks it.

Long jobs run in **controllers**, small state machines that drive the body tick by tick. Crafting, smelting, menus and equipment are short transactions in `server/runtime/AdvancedInteractionService.java` instead.

| Group | Controllers in `server/runtime/controller/` unless noted |
|---|---|
| Movement | `ServerNavigationController`, `ServerTravelController`, `ServerPathPlanner`, `ServerRetraceController`, `ServerFlightController`, `ServerLookController` |
| Getting out | `ServerEscapeController` |
| Mining and pickup | `ServerDigController`, `ServerVeinController`, `ServerItemPickupController` |
| Building | `ServerBuildController`, `ServerShelterController`, `ServerRestController` |
| Combat | `ServerFightController`, `ServerFightUntilController`, `ServerFleeController`, `ServerRangedUseController`, `ServerRangedVolleyController`, `ServerSpawnerHoldController` |
| Portals and trading | `server/runtime/ServerCastObsidianController.java`, `server/runtime/ServerBarterController.java` |

Most controllers implement `ServerController`; the two ranged ones run as transactions, and `ServerPathPlanner` is the route search that navigation and fights use. The other classes in that folder are shared helpers.

**Body jobs to call, not rewrite.** Some controllers already do a whole move a player makes without thinking. When a change needs one of these moves, start the job instead of building it again from single inputs:

- **Escape**, `ServerEscapeController`: the `escape` action, which the model sends as `do_step escape`. It looks at where the body is and picks a player's way out: swim up to air, walk to a dry bank, fill a flooded shaft, pillar or dig stairs out of a hole, or walk into cover from a shooter. It looks again after each move and hands back once the body has stood safe.
- **Spawner hold**, `ServerSpawnerHoldController`, with its rules in `SpawnerHold`: a `fight_until` for blaze rods in the Nether, or a `fight_target` on a blaze, with a fortress spawner seen within 24 blocks (with none in view, a `fight_until` looks round for one first). It builds a roofed one-cell shelter 6 to 12 blocks from the spawner, doorway facing it. By default it fights in the open while healthy and goes back into the cell to wall in and heal when hurt; `-Dmineagen.fight.spawnerHoldOpen=false` fights from the cell instead. The hold is on unless `-Dmineagen.fight.spawnerHold=false`; `roof:false` or `sneak:true` keep the ordinary fight, and for `fight_until` so do `pursue:false` or an explicit `x`/`y`/`z`.
- **Retrace**, `ServerRetraceController`: `travel_to` with `retrace: true`. It follows the route the body really walked, turn by turn, and each leg is an ordinary travel with its own sight, lava brake and brink guard.

### Perception

`server/perception/ServerObservationCollector.java` builds the observation the coordinator receives: the body (health, food, inventory, position), what is around it (blocks, entities, threats, incoming projectiles, sounds, lava flow, edges, portal frames), and the state of the current action and the last result. Helpers in the same folder score threats (`ThreatPerception`, `RiskModel`), remember seen terrain and routes (`SeenTerrain`, `RouteMemory`), and keep each observation inside its wire budget. `EyeFlightObservation` reports where a thrown eye of ender flew, using only what the agent itself saw.

### Reflexes and the reflex scheduler

Reflexes are the fast layer (System 1 in [the five layers](#the-five-layers)). They are rules the coordinator sends down, and the mod runs them every tick before actions, without waiting for the model.

```mermaid
flowchart TD
  T["Start of tick"] --> A["Accept new commands<br/>and write the action journal"]
  A --> R["ReflexEngine ticks"]
  R --> Q{"Does a rule fire<br/>for this agent?"}
  Q -->|"yes"| P["Pause the agent's action<br/>and move the body:<br/>leave lava, retreat, eat, take cover"]
  Q -->|"no"| X["ServerActionExecutor ticks the action"]
  P --> O["Results and observations go out"]
  X --> O
```

- `server/runtime/reflex/ReflexEngine.java` runs the rules. A firing takes the body through a reflex input lease; the paused action keeps its place and resumes afterwards.
- `server/runtime/reflex/ReflexScheduler.java` decides which rule fires for each agent: one at a time, by priority, with a time limit and a cooldown. A rule that fires over and over without progress is switched off. The defaults for standing in lava or fire, low air underwater, suffocation, a fusing creeper (`default-creeper`) and, in the End, dragon breath form a hazard floor that stays armed (`ReflexScheduler.FLOOR_HAZARDS`).
- `ReflexSpec.java` checks the rule format, `ReflexSensors.java` reads the world, `ReflexActions.java` moves the body, and `CommandFollower.java` decides when a reflex yields to a fresh model command.
- `default-owed-drops` goes back for kill drops a fight left behind, once the body has been idle 7 s with no hostile near. Fights make room for loot by throwing junk stacks.
- **Flag-gated: `MINEAGEN_INSTINCTS`** (off by default). When it lists `instincts` (or with `-Dmineagen.instincts=true`), `Instincts.java` turns on the instincts arm in the mod: the retreat stands aside from a chaser it cannot outrun, the eat default does not top up on harmful food, and `travel_to` fights a lone beatable mob instead of stopping. A stance change that only moves a default's numbers keeps its running firing. With the flag unset the mod behaves as before.

### Danger log

**Flag-gated: `-Dmineagen.watch=true`** (off by default). `server/watch/Watcher.java` records episodes, forecasts and progress, and `server/watch/DangerLog.java` writes one JSONL file per agent: each hit, when a threat first targeted the agent, how fast the first response came, and every reflex firing. It is for people reviewing runs; nothing in it reaches the model.

### Other mod packages

| Package | What it does |
|---|---|
| `server/goal/` | Compiles goals and checks them on the server, for example that the dragon really died |
| `server/audit/` | Marks a run as not autonomous after an operator command or takeover |
| `server/conversation/` | Routes chat, private messages and nearby speech to agents |
| `server/pov/` | Server side of `/mineagen spectate` and `/mineagen takeover` |
| `risk/` | Sends the watched agent's risk view to spectators |
| `world/` | Tracks which world regions changed |
| `mixin/` | Hooks into vanilla code |

## The bridge

The bridge is one TCP connection on `127.0.0.1`, port 25570 by default, carrying one JSON message per line (protocol version 2). Both ends prove they hold a shared secret with an HMAC challenge before anything else. Each agent's traffic is multiplexed over the same connection.

- Java side: `server/bridge/MultiplexedServerBridge.java`. It also keeps `server/bridge/DurableActionJournal.java`, a checksummed file in the world's data folder. Accepted actions are written to it every tick, and an agent whose acceptance is not on disk yet is held until it is.
- Node side: `coordinator/src/protocol-v2.mjs`. It refuses any host that is not loopback. `COORDINATOR_TO_SERVER_TYPES` and `SERVER_TO_COORDINATOR_TYPES` list every message type.

| Direction | Main messages |
|---|---|
| Coordinator to mod | `action_command`, `action_cancel`, `reflex_update`, `request_observation`, `inspection_request`, `task_view`, `planning_state`, `heartbeat` |
| Mod to coordinator | `observation`, `action_progress`, `action_result`, `inspection_result`, `plan_facts`, `entity_killed`, `conversation_event`, `task_view_request`, `heartbeat` |

Messages about one agent carry its goal revision, and messages from an old revision are dropped.

## Coordinator

The coordinator is the mind's support system, the plumbing layer. It does not decide what to do; the model does. It decides when to wake the model, what to show it, which tools it may use, and how to turn a tool call into body work.

Paths in this section are in `coordinator/src/` unless noted.

```mermaid
flowchart LR
  OBS["observation<br/>from the bridge"] --> WAKE["Wake loop<br/>wake-filter, planning-scheduler,<br/>agent-planner"]
  MEM["Memory<br/>notebook, task memory, facts"] --> INPUT
  VIEW["Live task view<br/>now header, now.route"] --> INPUT
  WAKE --> INPUT["Wake input"]
  INPUT --> PROV["Provider service<br/>Codex or Claude"]
  PROV --> TOOLS["Tool runtime<br/>native-tool-runtime"]
  TOOLS --> OPS["Compound helpers<br/>obtain, find"]
  TOOLS --> BOOK["Reflex book"]
  OPS --> CMD["action_command"]
  TOOLS --> CMD
  BOOK --> RU["reflex_update"]
```

**Startup.** `dynamic-main.mjs` reads the config through `dynamic-config.mjs`, then wires the agent registry, the planning scheduler, both provider services, the planner, the bridge client and the `DynamicCoordinator` that ties them together. In normal play the mod's coordinator launcher runs `dynamic-main.mjs` with Node; `npm start` in `coordinator/` runs it by hand.

### Wake loop

Calling the model is slow and costs usage, so most observations do not wake it.

1. An `observation` arrives and is stored.
2. If a tool the model started is still running, its own events are folded into it. `wake-filter.mjs` folds known hits and threats into a short "while acting" summary and wakes the model at once only for low health, a new kind of danger, or a discovery such as a fortress or a portal.
3. If a model turn is already running, urgent news becomes a **steer** into that turn. `danger-steer-coalescer.mjs` sends at most one danger steer every 2 seconds and summarises the rest.
4. Otherwise `agent-planner.mjs` asks `planning-scheduler.mjs` for a slot and starts a new turn. `native-wake-events.mjs` makes sure owed events, such as a failure, survive merges.
5. `work-lease-supervisor.mjs` times each provider call and action, giving a long action at least its own timeout.

While obtain recovers at low health, the low-health wakes are folded, so a steer the recovery has made stale does not reach the model.

The wake input, built in `wake-input.mjs` with the danger lines from `danger-lines.mjs` and the observation facts from `observation-facts.mjs`, holds the event, the goal, a `now` header, the danger line, recent results, memory and the observation. **Flag-gated: `ARENA_LEAN_INPUT`** trims the wake input to the facts the model decides on (`lean-input.mjs`). It is off in the coordinator by default, but the mod's launcher sets it to `1`, so it is on in normal play.

### Model providers

`provider-registry.mjs` lists two providers, and `provider-service.mjs` routes each agent to its own.

| Provider | Files | How the tools reach the model |
|---|---|---|
| Codex | `codex-service.mjs`, `codex-app-server.mjs` | Runs `codex app-server --stdio` and passes the tools as dynamic tools |
| Claude Code | `claude-service.mjs`, `claude-tool-server.mjs` | Runs `claude` with stream-json input and serves the tools over MCP on a loopback HTTP port, with a per-agent token |

Long Codex sessions rotate to a fresh session, and `context-carry-over.mjs` carries a summary across.

### Tools and contracts

- `native-minecraft-tools.mjs` defines the tool list (`MINECRAFT_DYNAMIC_TOOLS`), such as `do_step`, `observe`, `inspect`, `replaceAction`, `reflexes`, `notebook` and `taskMemory`, and the verbs `do_step` accepts (`STEP_VERBS`), such as `obtain`, `find`, `travel_to`, `fight_until` and `cast_obsidian`.
- `native-tool-runtime.mjs` runs every tool call and sends the resulting body work to the mod.
- `tool-descriptions.json` holds the reviewed text of each tool's description, and the coordinator refuses to define a tool without one. `tool-schema-contract.mjs` checks arguments against the advertised schema. `npm run test:contracts` in `coordinator/` tests these contracts.
- Compound helpers issue several body actions for one call. `obtain-runner.mjs` and `obtain-plan.mjs` get an item through its whole gather, craft and smelt chain using `coordinator/config/howto-index.json`. At low health, obtain recovers by itself (eats carried food or waits for natural regeneration, by the rule in `fork-rule.mjs`) and hands back `LOW_HEALTH` only at a real fork, with the reason. `find-search.mjs` searches for a block, biome or structure like a player would. It hands off to `find-fortress.mjs` for the walk along seen Nether fortress floor toward a spawner, and to `find-eyes.mjs` and `find-portal-room.mjs` for the stronghold.

### Route suggestions and `now.route`

`skill-fits.mjs` gives the model two hints:

- `routeLine` names the usual next step toward beating the game, for example "iron pickaxe" or "find a fortress". It appears in the wake input as `now.route`, and only when the goal is to beat the game. It is a suggestion; it issues no action.
- `skillFitsLine` names the one long skill whose preconditions hold right now. It appears as `skillFits`.

**Flag-gated: `MINEAGEN_INSTINCTS`.** With the instincts arm on, `routeLine` also asks for a stone sword after the stone pickaxe, moves food from the main inventory into the hotbar when eating is due, and names a food source in every dimension.

### Reflex book and default reflexes

`reflexes.mjs` holds the `ReflexBook`: one rule set per agent, made of the model's own rules plus the defaults. The model sets rules through the `reflexes` tool or a `reflexes` field on its tool calls and can turn a default off by name. The runtime sends the whole set to the mod as one `reflex_update` and resends it if the mod has not confirmed it. What fired comes back in the wake input as `now.reflexes`.

The 15 default reflexes in `DEFAULT_REFLEXES`: `default-lava`, `default-lava-flow`, `default-fire`, `default-air`, `default-edge`, `default-creeper`, `default-suffocate`, `default-fireball`, `default-arrow`, `default-retreat`, `default-eat`, `default-defend`, `default-blaze-cover`, `default-cover`, `default-owed-drops`. In the End, `DIMENSION_REFLEXES` adds `default-breath` and `default-end-throw` while the body is there. The model's 12 rules plus these 15 and the End's 2 fit the mod's cap of 29 (`MAX_REFLEX_RULES`, `ReflexSpec.MAX_RULES`).

**Flag-gated: `MINEAGEN_INSTINCTS`** (read from the coordinator's environment; the mod starts the coordinator with its own, so one variable sets both). With it on, the book sets an automatic stance (`fight`, `cautious`, `steady`, or `fortress` with a wither skeleton within 16 blocks in the Nether) from the running verb, health and dimension, and rewrites the health lines of the retreat and cover defaults the model has not replaced; the eat default fires below hunger 18. The wake input shows `stance <value> (auto)`. No stance key goes on the wire: it travels as the numbers in the default rules.

### Memory and notebook

Memory is its own layer, kept per agent under the coordinator's workspace. It lets the model pick up where it left off; it has not been shown to make agents better from one game to the next.

| Store | File | What it keeps |
|---|---|---|
| Notebook | `model-notebook.mjs`, `notebook-action-journal.mjs` | The model's own notes, kept apart from server receipts, saved as a checksummed log |
| Task memory | `task-memory-store.mjs` | Places, routes, progress, lessons, deaths and trails, through the `taskMemory` tool |
| Observed memory | `observed-memory-store.mjs` | Where things were seen, in 8-block cells |
| Chat | `conversation-memory.mjs` | Chat history, and which messages wake the agent |
| Experience | `experience-runtime.mjs`, `experience-lessons.mjs`, `experience-store.mjs` | **Flag-gated: `MINEAGEN_EXPERIENCE=lessons`**, off by default. Lessons from death and failure reviews, as rule ids with fixed-vocabulary slots, kept per player profile outside the checkout and carried into later games on other seeds |

### Live task view

`live-task-view.mjs` keeps a factual view of each agent's plan: the goal, the plan steps, what is verified, and the latest decision. It never chooses actions. It passes the `MINEAGEN_INSTINCTS` arm to `routeLine`. It builds the `now` header for the wake input (with `continuity-header.mjs`), sends the view to the mod as `task_view`, and saves it to disk. The mod passes it on through `server/LiveTaskViewSync.java` to the client's live windows.

### Other coordinator parts

| Part | Path | What it does |
|---|---|---|
| Decision log | `decision-log.mjs` | **Flag-gated: `ARENA_DECISION_LOG`**, on unless set to `0`. Records each decision and links it to its action. Budget per bot: `ARENA_DECISION_LOG_FILE_MB`, `_ROLLS`, `_SESSIONS`, `_QUEUE` (default 4 MiB, 2 rolls, 4 sessions, 64 queued rows; long runs and checkpoint games get 16 MiB and 7 rolls). Writes `session_start`, `rotated`, `gap` and `coverage` rows naming every pruned, rotated-away or dropped row |
| Strict spend | `strict-spend-runtime.mjs` | **Flag-gated: `ARENA_STRICT_SPEND_GATE=1`**, off by default. Sends every Claude call through a local spend gateway, for benchmarks |
| Voice | `voice/`, `voice-worker.mjs` | Optional speech: text to speech and transcription providers in `voice/`, and the voice supervisor and speech worker in `voice-worker.mjs` |
| Decision eval | `decision-eval/` | Replays recorded moments through the real model without running the tool calls |

## In-game agent instructions

The model's own instructions live in `coordinator/config/minecraft-agent/`:

- `AGENTS.md`: the agent's standing brief, including the default reflexes.
- `.codex/skills/minecraft-control/SKILL.md`: how to use the Minecraft tools.
- `.codex/skills/minecraft-control/references/`: `control-reference.md` (the tool contract), `strategy-guide.md`, `routine-examples.md` and `cookable-foods.json`.

`minecraft-agent-workspace.mjs` copies `AGENTS.md`, `SKILL.md` and `control-reference.md` into the coordinator's private agent workspace; the other references are read in place. Codex receives them in its developer instructions; Claude Code receives the same text in its system prompt file.

## Client UI

The client mod lives in `src/client/java/dev/agaminggod/mineagen/client/` and talks only to the server mod, never to the coordinator.

| Part | Path | What it does |
|---|---|---|
| Control center | `control/AgentControlClient.java`, `gui/AgentControlScreen.java` | Opens on `G`: create agents, pick provider and model, give tasks, pause, respawn. Every layout has a Now card with the agent's state, warnings, what it is doing, its last decision and its queue, built by `src/main/java/dev/agaminggod/mineagen/control/AgentNowCard.java` |
| Live windows | `control/LiveAgentWindows.java` | Separate windows with an agent's plan and model output |
| Spectate and takeover | `pov/` | See through an agent's eyes or drive its body |
| Overlays and skins | `presentation/RiskOverlayClient.java`, `render/` | Risk on name tags, provider skins |

The server side of the control center is `server/AgentControlSync.java`.

## Minecraft 26.x targets

One source tree builds for 26.1.x, 26.2 and 26.3. You pick the target with `-Pmc=<target>`; the default, 26.3, is set in `gradle.properties`, and `gradle/mc/26.1.properties` and `gradle/mc/26.2.properties` override it. `build.gradle` then adds that target's folder under `src/compat/` to the build.

```mermaid
flowchart LR
  SHARED["Shared code<br/>src/main, src/client"] --> SHIM["Shims with the same methods<br/>in every target"]
  SHIM --> A["src/compat/26.1"]
  SHIM --> B["src/compat/26.2"]
  SHIM --> C["src/compat/26.3"]
```

Shared code never calls a Minecraft API that moved between versions. It calls a shim instead: `McCompat`, `McBlocks` and `McEntityTypes` for the server, `McClientCompat` for the client, `TestCompat` and the test bases for tests. Mixins whose targets differ go in each target's own `mineagen.compat.mixins.json` or `mineagen.client.compat.mixins.json`, under `src/compat/<target>/`. The Gradle task `verifyMixinTargets` checks every mixin target against the real game jars with `scripts/check-mixin-targets.py`.

## Benchmarks and quality tooling

Gameplay changes are checked by playing, not only by unit tests. These tools live in `scripts/quality/`; its [README](scripts/quality/README.md) is the full guide.

| Tool | What it does |
|---|---|
| Edit loop | `check.mjs --incident ID` gives an offline verdict against the pull request base with no game and no model. Then one recorded incident is replayed with `run-incident.mjs` from `incidents/`. See the [edit loop](scripts/quality/README.md#edit-loop) |
| Single-mechanic tests | `test-*-live.mjs`: one mechanic on a live server, such as a bed, a shelter or a dragon fight, with no model calls |
| Practice-room batches | `room-batch.mjs`: plays many practice rooms on cloud machines or Windows PCs, with the new and old mod side by side, and merges the results. A room is judged by its pass rate over repeats |
| Scenarios | `run-scenarios.mjs`: fixed-seed scenarios from `scenarios.json` with a real model, alone or as paired A/B runs |
| Ladder | `run-ladder.mjs`: each link of the route from an empty inventory to the dragon, from `ladder.json` |
| Generality | `run-generality.mjs`: training fixtures graded by two judges from different model families |
| Long run | `run-long.mjs`: a whole game in a fresh world with the goal "beat the game". It stops when the dragon-kill advancement appears, at the time budget or at the spend cap, and writes a report with a milestone timeline |
| Gate report | `gate-report.mjs`: turns saved runs into a funnel from iron pickaxe to the Nether, with medians and before-and-after pairs |
| Scoring | `stage-score.mjs` scores one run folder; `stake-ci.mjs` posts the offline verdict on a pull request |
| Fixtures and save points | `fixture-servers.mjs` boots throwaway test servers fast; `make-checkpoint.mjs` turns a run into a save point |

Two more sets of tools sit beside them:

- `coordinator/src/benchmark/`: latency, paired A/B and long-run libraries, plus `coordinator/src/benchmark/spend-gate.mjs`, which admits a model call only if its worst-case cost fits the budget.
- `scripts/decision-eval/` with `coordinator/src/decision-eval/`: freezes recorded game moments, asks the real model several times what it would do, and grades the answers. `npm run eval:decisions:pr` in `coordinator/` is the quick pull request check.

Full-game rounds and saved run records are kept **outside this repository**, in a private archive named by `ARENA_PRIVATE_INPUTS`. Tests that need it are skipped by name when it is missing.

## Publication gate and CI

The repository is public, so every file, commit message and pull request text is scanned for private details before it can land.

```mermaid
flowchart LR
  E["Edit"] --> PC["pre-commit hook<br/>scan staged files"]
  PC --> CM["commit-msg hook<br/>scan the message and emails"]
  CM --> PP["pre-push hook<br/>scan branch names and new commits"]
  PP --> PR["Pull request"]
  PR --> CI["CI: scan the whole tree,<br/>the PR text and every commit"]
  CI --> T["Tests and builds"]
```

- `scripts/check-public-tree.mjs` is the gate. It fails on home-folder paths, private hosts and networks, credentials, recorded usage figures, private email addresses, non-public CI runners and large or binary files. `scripts/public-tree-exemptions.json` exempts single exact lines in files; text such as commit messages has no exemptions.
- `scripts/hooks/pre-commit`, `scripts/hooks/commit-msg` and `scripts/hooks/pre-push` run it locally: on staged files, on each commit's message and emails, and on pushed branch and tag names and the commits the remote lacks. Turn them on with `git config core.hooksPath scripts/hooks`.
- `scripts/pull-request-text.mjs` writes the pull request text and commit messages to files for CI to scan.

| Workflow | What it runs |
|---|---|
| `.github/workflows/coordinator.yml` | Runs the Survival checks on every selected commit. Pull requests, merge groups and pushes to main also run the privacy gate and any affected coordinator tests, mod builds, mixin checks and live server boots. The gameplay summary on same-repository pull requests is advisory. |
| `.github/workflows/pr-metadata-gate.yml` | Checks edited pull request text independently of the build. |
| `.github/workflows/reliability.yml` | Runs advisory Windows checks when the `WINDOWS_CI` repository variable is `on`. |
| `.github/workflows/release.yml` | On a version tag: builds the mod JARs for every target, checksums them, and adds the Windows package |

### Checking the Survival architecture

The [player comparison](docs/architecture.md#comparing-a-players-decisions-with-the-bots) groups 55 systems by thirteen questions about play. For example, could the bot hear an approaching threat, interrupt mining and still remember how much iron to collect?

1. [Select commits](scripts/ci-architecture-revisions.mjs). Branch and tag pushes include intermediate commits, even when a later commit undoes a change. A new ref includes its history outside the default branch and the commits in the push event. Pull requests include their commits and the proposed merge. Merge groups include the queued changes and their combined revision. Deleted refs have no new revision to check. Missing history, inconsistent event data or more than 256 selected revisions fail the job.
2. [Check the connections](scripts/check-architecture.mjs). Match the [source inventory](docs/architecture/systems.json) to the runtime, check module reachability from the coordinator, verify the [message paths](scripts/architecture/messages.json) in both directions and check key calls between components. These checks parse Java and JavaScript. A matching call site alone cannot establish that the game takes that path.
3. [Exercise each system](scripts/architecture/coverage.mjs). Required Node test files must run without failures, skips or pending cases. The check also rejects empty files and common placeholder callbacks. Each registered Java suite must finish and report a positive count in the completed core run. Some suites count scenarios and others count assertions, so the total is useful for checking execution only. CI also runs the voice checks and builds the default mod JAR. These checks use local fixtures and need no model account or recordings.
4. [Collect one log in Survival](scripts/architecture/live.mjs). A fixed planner issues one gather order on an offline Minecraft 26.3 server after spawn protection expires. The player must refuse to dig through its footing before swinging, move aside, break the log and pick it up without injury. Check every command against the matching result and acknowledgement, then check the block, inventory, damage and death counters.
5. **Turn back to iron.** Confirm the coordinator saw the exposed ore. Face away for 220 ticks so the short-term memory expires. A mine order behind a wall must leave the stone and ore intact. A second order must collect both exposed pieces without injury. Verify the blocks, inventory and mining and pickup counters. After scoring both tasks, a controlled hit must register on health and the damage counter.
6. **Check respawn separately.** The test now kills the player. The coordinator must tell the planner about the death, accept one respawn and confirm the new body at the assigned spawn point with full health. A request from the previous life must be rejected. Every action that starts, including respawn, must report ordered start and end times and server ticks. A crash, missing evidence or failed shutdown fails the job.
7. Require the architecture matrix and the other selected jobs to succeed. Only ready pull requests and the merge queue publish the `Coordinator (Linux)` check. Drafts and pushes use distinct names. Repository branch protection determines whether the check blocks a merge.

Run the same checks from the repository root with Node 22, Python 3, JDK 25 and the [build prerequisites](DEVELOPMENT.md) installed. Use a shell with pipeline failure reporting so a failed build cannot be hidden by the log writer.

```bash
set -euo pipefail
npm --prefix coordinator ci --ignore-scripts --omit=dev --no-audit --no-fund
node --test scripts/architecture/index.test.mjs scripts/tests/architecture-*.test.mjs scripts/tests/ci-architecture-revisions.test.mjs
node scripts/check-architecture.mjs
./scripts/fetch-libs.sh
log=$(mktemp)
./gradlew verifyCore --rerun :voice-addon:verifyVoiceAddon --rerun jar :voice-addon:jar --no-daemon --console=plain -x sourcesJar | tee "$log"
node scripts/architecture/java-results.mjs "$log"
grep -Eq '^PASS: [1-9][0-9]* voice-addon assertions$' "$log"
python3 -B scripts/live-server.py --target 26.3 --skip-build --architecture
```

When adding a source file, assign it to one system in the inventory. Use a function override for a responsibility that lives in another system's file. Register a new system's test files or Java suites in the coverage list, and update the message paths when changing the wire protocol. Test a failure at the receiving end as well as a successful send. A passing build still needs [in-game comparisons](scripts/quality/README.md#which-test-to-run) to show whether play improved.

## Tests

| Suite | Where | How to run |
|---|---|---|
| Java unit and verification tests | `src/test/java/`, plus per-target bases in `src/compat/<target>/testJava/` | `./gradlew check`, `./gradlew verifyCore` |
| Coordinator tests | `coordinator/test/` | `npm test` in `coordinator/`, through `coordinator/scripts/run-public-suite.mjs` |
| Contract tests | `coordinator/test/` | `npm run test:contracts` in `coordinator/` |
| Script tests | `scripts/tests/`, `src/test/python/` | Node and Python tests for the publication gate, change selection, private inputs and the live-server harness |
| Live gameplay tests | `scripts/quality/test-*-live.mjs` | One mechanic on a real server; see [Benchmarks and quality tooling](#benchmarks-and-quality-tooling) |

## Distribution

- `scripts/install-distribution.ps1` is the Windows installer inside the release ZIP. The Gradle task `packageWindowsDistribution` builds that ZIP.
- `server-template/` is the skeleton for headless test servers; `runtime/` holds local state and is mostly ignored by git.
- `voice-addon/` is the optional Mineagen Voice mod, which gives agents spatial voice through Simple Voice Chat.

For building and running, read [DEVELOPMENT.md](DEVELOPMENT.md). For working on the code as an agent, read [AGENTS.md](AGENTS.md).
