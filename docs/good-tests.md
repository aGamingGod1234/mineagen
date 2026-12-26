# Good tests

These tests have caught a real mistake. Do not delete or weaken one to make a change pass or to save time: if one fails, suspect the change first.

The list was built on 26 December 2026 from the last 30 days, by script, from two places:

- **CI:** the test failed on a pull request or on main and passed again on a later commit that changed code the test uses. The number is how many failing commits that happened on.
- **Local:** the test failed while an agent was working, the agent changed code the test uses and not the test itself, and it passed again. The number is how many agent sessions that happened in.

A test that failed only while it was being written does not count.

A test that is not on the list is not a bad test. It may guard something nobody has broken yet.

"Also flaky" means the test has also failed and then passed on the very same code.

287 Node tests in 120 files, and 11 Java checks in 8 files.

## Node

### `action-work-lease.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a background build that asked for 600 s is still running at 600 s | 0 | 2 |

### `agent-planner-concurrent-leases.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a rejected stale cancel restores the pending navigation deadline and survives 131 seconds | 0 | 1 |

### `agent-planner.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| native planner renews healthy tool work without letting provider events shorten its body budget | 0 | 1 |

### `blaze-errand-guard.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| default cover reaches native wire without using the twelve model slots; hazard/shield priorities still win | 0 | 1 |

### `boat-runner.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a session starts the coordinator on the machine, carries the bridge, copies a refreshed sign-in back and deletes the machine | 0 | 3 |
| boat runner | 0 | 3 |

### `body-overlap-rejected-controls.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| accepted after through an earlier handle still ends continuation and waits for the current leg | 0 | 1 |
| replacement rejected while a blocking keepGoing call runs leaves its continuation intact | 0 | 1 |

### `checked-body-coverage.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| every fake body a body-helper test drives checks its moves against the real tool | 1 | 24 |
| every source module that sends a body moves is listed as a body helper | 2 | 4 |
| tests call the body helpers through the checked entry points, so every body they pass is checked | 1 | 1 |
| a checked body refuses what the real tool refuses, including an act assigned after the wrap | 1 | 0 |

### `checkpoint-batch-loop.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| checkpoint batch gives created machines a boat deadline and deletes them at the end | 2 | 2 |
| checkpoint batch loop | 1 | 1 |
| checkpoint batch puts a game back in the queue when its launch never ran, without dropping the machine | 1 | 1 |
| checkpoint batch stops a game that stalls at the start and plays it again on the next sign-in | 0 | 1 |

### `checkpoint-batch-lost-machines.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| checkpoint batch does not hand a game back to the machine it just died on while another machine can take it (also flaky) | 0 | 2 |
| checkpoint batch lost machines (also flaky) | 0 | 2 |
| checkpoint batch drops a machine boat no longer knows and replays its game on another | 0 | 1 |
| checkpoint batch drops a machine whose launches end without a done file twice in a row, and plays on the rest | 1 | 0 |

### `checkpoint-batch-outages.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| checkpoint batch keeps trying to take the sign-ins off when boat is out as the batch ends | 2 | 0 |

### `checkpoint-batch-signin.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| checkpoint batch probes each sign-in before it starts and moves games off one whose answers fail as overloaded | 0 | 1 |

### `claude-service.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| ClaudeService | 0 | 17 |
| Claude rotates at a tool boundary and delivers the executed tool result once in the same active turn | 0 | 8 |
| a cold handoff whose control join times out still runs the replacement session without an interrupt | 0 | 7 |
| a steer queued before a rotation handoff moves to the replacement session once, with the RUNNING early return | 0 | 7 |
| Claude carries a failed tool result across a first-turn boundary rotation exactly once | 0 | 3 |
| a late detached outcome rides on the next mid-turn continuation exactly once | 0 | 3 |
| rotation waits for hysteresis, happens after a finished turn with a prewarmed session, and carries recent calls and conversation | 0 | 3 |
| a goal change during old-process retirement cannot overwrite the promoted Claude session | 0 | 2 |
| a handoff session that starts over the threshold rotates again only after it grows | 0 | 2 |
| a late detached cancellation never retires the replacement session and only reaches carry-over | 0 | 2 |
| one long Claude turn repeats funded handoffs, each result reaching the model once | 0 | 2 |
| Claude books a call that was still streaming when its tool request triggered the handoff | 0 | 1 |
| Claude books the calls of a retired process that never reports a result, and the replacement result adds to them | 0 | 1 |
| Claude rejects a queued tool call from the retired route without executing it | 0 | 1 |
| a late detached outcome survives an end-of-turn rotation and reaches the next turn | 0 | 1 |
| a steer that never reaches a tool boundary is rejected so the coordinator defers it | 0 | 1 |

### `codex-exec-yield.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a hung step still hands control back to the model at the yield | 0 | 45 |
| a step outlasting the exec yield costs the model an extra call | 0 | 45 |
| with the switch on, a step longer than the yield returns in the first exec reply | 0 | 45 |

### `codex-service.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| native stdio batches replay early success, failure and tool completion in wire order | 0 | 1 |

### `combat-facts.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| bailout and attacked-only threats lead with immediate defense, not another fight | 0 | 2 |

### `combat-threats.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| fight and flee calls require exact observed target ids | 0 | 1 |

### `concurrent-plan.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a supply trip that takes the place of a named dig runs as far as it does without the switch | 0 | 1 |

### `continuity-header.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| without a model-authored intent the header names no intent or next step | 0 | 2 |
| the wake header states only known absence of a persistent guard | 0 | 1 |

### `contracts-refresh.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the merged howto description differs from the knowledge text only in its own paragraph, independently of its enum | 0 | 1 |

### `danger-contexts.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a context wake leads with the entry and lists dangers; a danger wake names the dangers no rule senses | 0 | 1 |

### `danger-glance-goal-line.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| danger line leads the wake and the raw side glance is not repeated in the player facts | 0 | 1 |

### `decision-eval-cli.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| an older cache is imported only where build, prefix, wake, profile and runtime provably match | 0 | 41 |
| eval.mjs refuses a held-out run without the committed hash and an unknown baseline | 0 | 34 |

### `decision-eval-codex-route.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the route is read from the operator Codex config: a provider table, openai_base_url, or none | 0 | 27 |

### `decision-eval-fixture-validator.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| concrete universe covers tool actions, material boundaries and maximum sequence length | 0 | 27 |
| whole-array and indexed-object valid powder-to-eye chains pass concrete search | 0 | 27 |
| bad-before-good precedence applies to the closed gate and secondary search | 0 | 24 |
| secondary concrete search finds no production-good counterexample in progression cases | 0 | 24 |

### `decision-eval-judge-report.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| Codex judge CLI returns schema-checked verdicts without the removed provider | 0 | 34 |

### `decision-eval-predicates.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| targetsEntity resolves targetId through observed entities; usesItem covers explicit, held and food items | 0 | 1 |

### `decision-eval-verdict-cli.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| P2-3: candidate-only comparisons need the same coverage; an outage or ungraded answers are INCONCLUSIVE | 0 | 34 |

### `decision-log.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a long run or checkpoint game starts its coordinator with the run-long decision log budget | 0 | 1 |

### `decision-stake.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| lava cannot be masked by a low-health fork, and accepting every fought-mob hit goes red | 0 | 3 |

### `default-lava-flow.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| flow default can be removed independently, rearms at dimension change, and keeps all model slots | 0 | 1 |

### `default-reflexes.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| steady equals the default set; each stance changes only its numbers | 0 | 1 |
| the shared fixture the mod parses is exactly the default payload the coordinator sends | 0 | 1 |

### `dragon-fight-facts.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a fountain landing is one urgent wake with the head and the vanilla perch rules | 0 | 2 |

### `dynamic-bridge-recovery.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| per-agent transaction intake is bounded and an unadmitted goal control remains replayable | 0 | 2 |

### `dynamic-inbox-storage.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| failed admission never acknowledges a wake | 0 | 3 |

### `dynamic-main.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| new agent readiness does not wait for a stale catalog refresh | 2 | 4 |

### `dynamic-native-supervision.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| actual wire position progress prevents false factual stall | 0 | 1 |

### `dynamic-receipt-latency.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| ACK publication failure retries the exact durable receipt without another storage write | 0 | 7 |
| a conflicting terminal cannot block a later correlated action receipt | 0 | 7 |
| delayed durable completion after disconnect cannot ACK the replacement connection | 0 | 7 |
| failed authoritative storage retries without losing terminal evidence or failing gameplay | 0 | 7 |
| live terminal and later observations pass a delayed durable receipt, but ACK waits | 0 | 7 |
| shutdown is bounded with stuck receipt storage and leaves the result unacknowledged | 0 | 7 |
| shutdown releases a second blocking action before stuck terminal storage settles | 0 | 7 |
| uncorrelated stale terminal withholds ACK without blocking the next valid receipt | 0 | 7 |

### `failure-schema.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| every result code a Java or coordinator producer can emit is catalogued | 20 | 92 |
| each validity condition is tied to the check at every producer of its code | 6 | 31 |
| every catalogued failure carries a blocker and a validity condition, or says why it cannot | 2 | 13 |
| a named range predicate is witnessed only with the polarity that rejects | 0 | 2 |
| the model-facing failure replaces message and execution flags instead of repeating them | 0 | 2 |

### `fight-full-ids.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| fight_until matches remembered drops only through wantsDrop | 4 | 3 |

### `find-portal-room.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a search hands back after a few dead spots in one call | 0 | 1 |
| a spot the walk could not reach is not offered again, and the next spot is tried in the same call | 0 | 1 |
| heard-lava digs keep to the search circle and a safety stop from the step after the stairs ends the search | 0 | 1 |
| known masonry covering a floor prevents treating its wall as walkable footing | 0 | 1 |
| masonry is not a portal-frame success, including without remaining eyes | 0 | 1 |
| walks that end a block short of their floor do not go back and forth between two floors | 0 | 1 |

### `find-search-eyes.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| find.unseenHeading: a flight back with no heading walks on along the last shown heading, or throws again; off refuses on every find | 0 | 11 |
| stronghold route states the skill inside ROUTE_BYTES | 0 | 1 |

### `find-search-water-transition.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the remembered open-sky spot under cover still counts as outside after ascent | 0 | 1 |
| water surface search re-enters ascent after a building leg descends, then resumes surface walking | 0 | 1 |

### `fire-escape.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| hazard danger events pay for landing and burn facts while other triggers keep terrain detail | 0 | 1 |

### `fixture-host.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| fixtureClock high-rate sleep syncs promptly without a 100 ms wall stall | 0 | 1 |

### `fixture-run.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| production incident help and invalid setup finish without Java or a live slot | 1 | 1 |

### `fixture-servers.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| warmBoots boots the next case while the current one runs and thaws it when taken (also flaky) | 1 | 12 |
| a server booted ahead holds a free live slot until its case takes it, and boots on demand when none is free | 0 | 3 |
| warmBoots reads the playing server tick time while the next case boots ahead and when the case ends | 0 | 3 |

### `food-floor-route.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a lit portal waits for the floor and the wood before the entry | 0 | 2 |
| a portal cast underground is entered with what is carried: no climb back up for food | 0 | 1 |
| the count reaches the floor, and a herd in view is taken whole | 0 | 1 |

### `food-stock-release.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a food hand-back releases the stock at any hunger or health, with the restock suffix when low | 0 | 1 |
| a wood obtain that found no source lets the trip go down with the wood it has | 0 | 1 |
| down a mine the stock step gives way, and food is hunted only once none is carried | 0 | 1 |
| four cooked meat with no animal in view and nothing to cook releases the stock | 0 | 1 |
| the food stock heads the route at game start, after the wooden pickaxe | 0 | 1 |
| the production view releases the trip wood after a failed wood obtain, until a death | 0 | 1 |

### `fortress-gold-route.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| every carried gold armour piece is preferred, but any worn piece preserves the old route | 0 | 1 |
| gold is not presented as a remedy for angry piglins or brutes | 0 | 1 |
| no worn gold adds optional nearby preparation while retaining fortress progress | 0 | 1 |

### `generality-judge.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| Windows fake npm CLIs exercise subprocess output and nonzero exit metering without paid calls | 2 | 1 |

### `goal-spec-translator.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| agent planning guidance leaves suggestions revisable and preparation bounded by capability | 0 | 1 |
| ladder item lists retain all factual leaves through translation | 0 | 1 |

### `headless-cli.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| help is secret-free and importing the module has no execution side effects | 0 | 15 |

### `hearing.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the model is told it can hear, within the instruction budgets | 0 | 1 |

### `howto.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the committed index is generated for the pinned Minecraft version | 0 | 1 |

### `idle-wake-signature.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| benchmark: noise heartbeats no longer wake an idle model, real changes still do | 0 | 6 |

### `java-wire-schema-free-text.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| every text field the coordinator bounds in a snapshot is classified | 0 | 1 |

### `jsonl.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| counts UTF-8 bytes and rejects an oversized frame before a newline | 0 | 1 |
| detaches an incomplete Uint8Array before caller reuse | 0 | 1 |
| fragment processing scales with the number of appended segments (also flaky) | 0 | 1 |
| recovers after fragmented invalid UTF-8 and escaped duplicate names | 0 | 1 |
| rejects blank, malformed, scalar, and incomplete frames | 0 | 1 |

### `kit-habit-iron-trip-runtime.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| an iron kit obtain down a mine opens one top-up; the next iron kit obtain soon after does not | 0 | 22 |
| kit.tripOverrule: ironTrip:false skips the trip that was due and says so; the next iron kit obtain may still run one | 0 | 1 |
| needed ore in reach that stops the iron trip hands its own line back, not danger, with the kit time | 0 | 1 |
| with MINEAGEN_IRON_TRIP_ARMOUR=off the iron kit obtain hands back with no top-up | 0 | 1 |

### `kit-habit-runtime.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| after obtain succeeds, the body crafts the missing shield from held iron and wood and wears it | 0 | 1 |
| danger during a kit equip hands back obtain interrupted, with the equip still running | 0 | 1 |
| iron the route still needs is not spent on armour; spare iron is | 0 | 1 |

### `kit-habit.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| armour comes only from iron the route does not still need | 0 | 1 |
| the habit waits while the body is hurt or the sample has no inventory | 0 | 1 |

### `late-game-end.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| End defaults follow the dimension: armed on entering the End, gone on leaving | 0 | 1 |

### `late-game-eyes.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| an eye that left the hand but was never seen in flight does not stop later finds from throwing | 1 | 1 |
| the Overworld crafts the margin it brought home, not only the 12 the frame needs | 0 | 1 |

### `layer-rules.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| no new mob range, health level or food level is set from a number outside the danger sense | 6 | 16 |
| the coordinator plumbing files do not grow | 13 | 6 |

### `lean-danger-wake.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| lean wakes are the survival decisions: danger triggers, low health, hazards and a low-health bail-out | 0 | 1 |

### `messages-saved-together.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| of what a new session leaves behind, only messages to the bot that no turn was accepted with are told | 0 | 2 |

### `minecraft-control-reference.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the always-loaded player instructions stay a few KB: the role, steps, the route, seven rules and reflexes on | 2 | 8 |
| each narrow action topic names every field the action accepts, optional ones marked | 1 | 2 |
| compact instructions keep decision, danger, recovery and verification rules with strong references | 0 | 1 |
| portal crossings and dragon damage are discoverable topics that state the existing tool contracts | 0 | 1 |
| survival guidance: always-loaded first-call rule and default reflexes, details in the survival topic; eye contracts explain landing and reserves | 0 | 1 |
| the in-game instructions are model-neutral and name the forks the body stops at | 0 | 1 |

### `minecraft-strategy-reference.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| strategy knowledge is an on-demand capabilities section with bounded whole topics | 1 | 3 |
| the End topic carries a directly valid optional cloud rule without another syntax read | 1 | 2 |

### `model-fact-delivery.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| goal changes preserve certain observation facts and interruption after provider activity keeps the exact view | 0 | 2 |
| idle compaction invalidates only the matching thread between completed native turns | 0 | 2 |

### `model-health.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| model health reads the play agent's answers and turns inside the window, as game.modelLatency counts them | 0 | 1 |

### `native-event-input.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a death wake names the death and the hostiles at the respawn point, not the failure the death ended | 0 | 1 |
| native death input keeps last live inventory, recovery, and empty current items | 0 | 1 |

### `native-minecraft-tools.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a survey drops bulk-terrain block searches the server refuses when something else is still searched | 0 | 1 |
| advertised native actions exactly match Java model-authored dispatch | 0 | 1 |
| every native actionType entry point advertises exactly the catalogue enum and admits the same set | 0 | 1 |
| integration-dependent guidance names the merged situation and exploration fields | 0 | 1 |

### `native-runtime-publication-lifecycle.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| cancellation deadline covers undrained publication and retains physical ownership until terminal receipt | 1 | 1 |
| disposal during undrained cancellation fences replacement and permits the next lifecycle | 1 | 1 |
| disposed finishing sequence releases ownership during metadata and old finally preserves new reservation | 1 | 1 |
| frontier waits for hydration and current facts but returns before optional checkpoint settles | 1 | 1 |
| replacement is fenced when lifecycle disposal follows the exact terminal receipt | 1 | 1 |
| replacement never dispatches after an unconfirmed cancel deadline | 1 | 1 |
| send completion is not cancellation acknowledgement, and send failures allow an exact retry | 1 | 1 |

### `native-tool-compaction-coverage.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| postAction inventory fallback preserves cheap facts and labels projected item fields | 0 | 1 |
| provider postAction fallback unions prior section omissions with newly omitted sections | 0 | 1 |

### `native-tool-measurement.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| native measurement reconciles exact presented UTF8 bytes, families and per-turn isolation | 0 | 1 |

### `native-tool-reference-regressions.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| every advertised native reference example passes the normalization boundary | 0 | 1 |

### `native-tool-runtime.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| an armed danger interrupt lets quick authored sequence steps finish and returns at the first lasting step | 0 | 8 |

### `need-sources.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| pearlHuntLine names the nearest walkable enderman within 16 m while pearls are open | 0 | 1 |
| seen spawners and source mobs are remembered and offered as blaze rod and pearl leads (d6-nether-a saw the spawner 23 m away, then lost it) | 0 | 1 |
| the options line lists remembered sources nearest first, then typical ways, within its byte cap | 0 | 1 |
| unmet roots the step line already counts still get their options | 0 | 1 |

### `notebook-action-journal.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| actions that never reached the bridge are settled history, not unknown outcomes (also flaky) | 0 | 1 |

### `observed-memory-store.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| clear detaches an old load and fences its eventual result from a new lifecycle | 0 | 1 |

### `obtain-cleanup-runtime.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| production cleanup interruption returns the current live break without premature cancellation | 0 | 1 |
| production explicit lifecycle cancellation outranks simultaneous raw interruption at finalization | 0 | 1 |

### `obtain.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| re-check P2 8: the live harness ends the run at a hand-back by default, with no fight, flee or wait | 0 | 3 |
| room water-8-y-54: a walk to the far bank of a lake goes in legs and fills at the near bank once it is in reach | 0 | 1 |
| scripted gate seed 2: in a flooded stair, the move off an ore out of reach is back up the way the body came, not tunnels refused in the water | 0 | 1 |
| the raw iron in hand smelts while the next vein in view is mined (furnace waits were 1.9 min of a kit) | 0 | 1 |

### `openai-speech-provider.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| OpenAI gives the first thirteen new automatic agents distinct built-in voices from any hash start | 1 | 1 |

### `plan-order.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the Overworld start keeps plan order and the End leads with crystals | 0 | 1 |

### `portal-bed-route.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a respawn already set by the portal needs no step; one set far away does not count | 0 | 2 |
| nothing in reach: enter now and say why the bed is skipped; never a wool search | 0 | 2 |
| three matching wool held: craft the bed, then place and use it | 0 | 2 |
| wool in view: adult unsheared sheep of a known colour and wool blocks, counted per colour | 0 | 2 |
| a bed held at the lit portal: place it by the portal and use it, ahead of entering | 0 | 1 |
| a bed in view: use it when it is by the portal, otherwise move it there | 0 | 1 |
| every portal bed line fits the route budget unclipped with long colours and far coordinates | 0 | 1 |

### `portal-cast-hand.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| primary step help names direct frame casting after a portal build refusal | 0 | 1 |

### `portal-door.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| ready crossing keeps a reachable bed and does not change other preparation experiments | 0 | 3 |

### `portal-entry-guidance.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a lit portal names entry even when casting supplies are no longer held | 0 | 2 |

### `portal-entry-handback-runtime.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| model descent resumes observed passages with the original room boundary; new goal resets origin | 0 | 3 |
| recorded stationary NO_ROUTE hands entry decision back after one walking leg | 0 | 3 |
| with failed spots remembered, the recorded stationary NO_ROUTE walks the next passage in the same find | 0 | 1 |

### `portal-stock-gate.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the floor's look-for step at the portal gives the gate the meat held, and a short gate hunt lets the next walk in | 0 | 2 |
| the re-kit after a death holds the walk back for food, not for the rest of the kit | 0 | 1 |

### `prerequisite-sources.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| full game: pearls partly gathered keep their place on the plan line, and a pearl source in view leads the options | 0 | 2 |
| full game: open pearls price each source from the gold held, sightings and the time of day | 0 | 1 |

### `private-inputs-skip.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| every manifest selection goes through privateTest or privateModule in its file | 0 | 58 |

### `protocol-v2.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| Minecraft reads planning_state.stepStatus under the same name and bound, and old servers ignore it | 0 | 1 |
| every field serialized in a Java threat row survives coordinator ingress | 0 | 1 |
| every threat and survival signal the Java mod can emit passes the coordinator schema, in entries and changed facts | 0 | 1 |
| planning_state.waiting is display only: it needs stepStatus and takes only known values | 0 | 1 |
| the Java signal contract rejects an unlisted constant emitted only at distance one | 0 | 1 |
| the Java signal contract rejects computed, literal and bulk emission forms | 0 | 1 |

### `quality-fixture-exit.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a fixture moved onto finishRun exits 2 when it cannot run, and 0 for --help | 0 | 6 |
| every live fixture reports through finishRun unless it is still on the shrinking list | 0 | 3 |

### `quality-fixture-tick-rate.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| only fixtures the A/B showed at 60 TPS take FIXTURE_TICK_RATE; the rest stay at 20 | 1 | 12 |

### `quality-long-runs.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a dropped registration audit row still starts the play window and a missing start is loud | 1 | 2 |
| death remains terminal without continuation; completion still ends early; missing start spends only preparation budget | 1 | 2 |
| real runner entry point keeps a full 30/60-minute goal-start window across death | 1 | 2 |

### `quality-room-card.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| --valid with --card is refused as a bad argument | 0 | 2 |

### `reflexes.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the book replaces by id, removes, bounds the set, and reports firings once in a short wake line | 0 | 14 |
| the coordinator vocabulary matches the mod vocabulary (ReflexSpec.java) | 0 | 1 |

### `rejection-reporting.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| closed-set arguments name the accepted values and the rejected one | 0 | 1 |

### `respawn-recovery.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| elapsed age and the loaded-tick lifetime give no countdown or recovery advice | 0 | 1 |

### `retreat-recovery.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a blaze starts a hold only once the body is really sprinting away | 0 | 1 |
| a body that cannot heal keeps the low retreat line of the fight it is in | 0 | 1 |
| a body that recovered beside its pursuer is protected again when it drops low again | 0 | 1 |
| a chase or return into the attacker cannot take the body from an escape | 0 | 1 |
| a later escape cannot excuse charging first, and a safe first move is still available | 0 | 1 |
| a mob that comes and goes gets one eight-second hold, not a new one at every sighting | 0 | 1 |
| a pursuer at nine HP immediately raises the retreat line even inside a fight | 0 | 1 |
| a starving body with a chaser on it may strike back: no order is held where nothing heals | 0 | 1 |
| absolute heading and coordinates protect the same approach from every view | 0 | 1 |
| after ten seconds with no pursuer a new attacker starts a new hold | 0 | 1 |
| continuing pressure cannot refresh the deadline or a remembered sample restart it | 0 | 1 |

### `room-batch.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| room-batch unit | 0 | 61 |
| the room launch returns at once and leaves only the helper running, so ssh never waits out a room | 0 | 49 |
| the room launch writes its job file in the same call | 0 | 38 |
| warm boat pool (also flaky) | 2 | 15 |
| a stop during prepare gives a machine back to the pool only once its upload has ended (also flaky) | 1 | 14 |
| the batch bundle holds every file the live fixtures import and every repository file they name | 0 | 12 |
| rooms start on the first machine while a later one is still coming up, and a pool with release() keeps its machines (also flaky) | 1 | 10 |
| leases are exclusive across processes, the lease of a batch that died is broken, and a live one is kept however old its heartbeat | 0 | 3 |
| review fixes: a stuck upload is set aside, a never-written mutex is broken, and machines started at once share one start budget | 0 | 2 |

### `route-line.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a lit portal suggests entering with optional preparation; the Nether and the End have their own steps | 0 | 2 |
| a carried frame still needs the lighter, without gathering casting buckets first | 0 | 1 |
| carried obsidian skips only casting needs and retains current tools, shield and survival facts | 0 | 1 |
| retained scoped portal bypasses kit and food quotas with only route tools left to decide | 0 | 1 |
| review: a shield lost after the portal is lit or the Nether visited does not hold the route back | 0 | 1 |
| review: obtain counts are totals to hold, and a filled bucket counts toward the two | 0 | 1 |
| the route walks the usual Overworld order from nothing to a lit portal | 0 | 1 |

### `seen-resources.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| remembering stays cheap on a busy scene: 600 local rows and 24 resource rows a sample, 200 samples, memory bounded | 0 | 1 |

### `settle.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| room-batch.mjs stops clear rooms early in a comparison by default, and the benchmark never does | 0 | 5 |

### `skill-fits-rekit.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a respawn after a Nether death with a known portal re-kits before the portal return | 0 | 1 |
| live view: a Nether death and an empty Overworld respawn get the re-kit, not the walk back; re-entry settles it | 0 | 1 |

### `skill-fits.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| skill line: plan has-checks and an open Nether entry feed it; it follows goalNow in the encoded wake | 0 | 2 |
| fight_until enderman: pearls open, an enderman within 24 m, a melee weapon | 0 | 1 |

### `skill-jobs.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| runtime: a habit's turned obtain stays blocking with jobs on, as an order and after a predecessor | 2 | 5 |
| a death or a new goal ends the job with no wake and no lease left | 0 | 2 |
| a fight or flight order waiting on a job's stop is refused as stale when the body dies meanwhile | 0 | 2 |
| a stop that gives up waiting leaves the job's end to wake the model, and its stops the model's again | 0 | 2 |
| game: background jobs on, stops the model's: a hit starts a turn within 10 s while the job runs on | 0 | 2 |
| mob steers: a hostile, its arrow, a creeper, a hit with an attacker; not lava, fire, air, a fall, a cloud or a hit from nothing | 0 | 2 |
| mob stops: a hostile near, a mob's hit and a blaze; not a fall or lava | 0 | 2 |
| modelOwnsJobStops off: a danger wake starting a turn cuts the job, as the danger steer cut the blocking call | 0 | 2 |
| modelOwnsJobStops on: a mob stop at low health still ends the job | 0 | 2 |
| modelOwnsJobStops on: a mob stop wakes the model once per episode and the job goes on; other stops end it | 0 | 2 |
| modelOwnsJobStops on: a wake for lava, fire, air or a fall starting a turn still cuts the job | 0 | 2 |
| modelOwnsJobStops on: one leg's stop seen twice (obtain, then find) counts once toward the cap | 0 | 2 |
| modelOwnsJobStops on: past the cap of mob stops the job stops for the next one | 0 | 2 |
| game: background jobs on, stops off: RUNNING within 2 s, and the hit ends the job, whose result wakes the model | 0 | 1 |

### `stage-plan-progress.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the coordinator wakes the model once with no_progress when quiet samples show no plan progress for the threshold | 0 | 2 |
| a long climb back toward the step after the fact is stated is not stated again | 0 | 1 |

### `stronghold-eye-runtime.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| production stronghold find throws, follows recorded eye and resumes only in the same scope | 0 | 1 |

### `surface-food-route.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| lit portal entry and post-Nether rebuild never acquire a new food quota | 0 | 3 |

### `survival-advice.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| low-health casting advice respects its UTF-8 route budget including the ellipsis | 0 | 1 |

### `switches.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| the Java Switches mirror resolves and describes the same values as the coordinator registry | 5 | 33 |
| every reader reads its switch through the registry, and no switch variable is parsed anywhere else | 0 | 27 |
| describeSwitches gives one log line and a JSON-safe record | 0 | 1 |

### `system1-habits.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a dig down below the food stock turns into the obtain and says so | 0 | 1 |
| an order no habit touches passes through synchronously, unchanged, with nothing done | 0 | 1 |

### `task-memory-store.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| same-key successors survive failure, other keys coalesce independently, and flush drains queued versions | 1 | 1 |

### `threat-trend-heal.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| heal nudge with a task: 4 hearts and food in reach is one urgent edge, debounced | 0 | 1 |

### `token-budget.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a wake with the recorded section mix stays inside its byte budget, full and lean | 0 | 1 |

### `tool-contract-coverage.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| every model-facing contract change requires its reviewed claim-table entry to change | 2 | 60 |
| model-facing contract bytes remain within the pinned baseline budgets | 0 | 25 |
| every inventoried claim has a concrete predicate and executable evidence or an explicit exception | 0 | 18 |
| every Java behavioral witness is reachable from the CI verification entry point | 0 | 4 |

### `tool-response-summary.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| all supported families use fixed vocabulary and tool names never copy arbitrary identifiers | 0 | 1 |

### `voice-edge-cases.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| interactive TTS deadline falls back per line without disabling healthy speech | 0 | 1 |

### `voice-supervisor.test.mjs`

| Test | CI | Local |
| --- | --- | --- |
| a stalled channel probe replaces the exact worker and recovers without overlapping physical probes | 0 | 2 |
| startup timeout aborts its one owned attempt before any replacement begins | 0 | 2 |

## Java

| Check | CI | Local |
| --- | --- | --- |
| `BridgeJournalGroupVerification.verifyPersistentOutageReturnsUnrecordedActionsToTheModel` | 2 | 0 |
| `BridgeJournalGroupVerification.verifyResultLeavesInTheTickItCompletes` | 2 | 0 |
| `BridgeJournalGroupVerification.verifyShortOutageHoldsOnlyUnrecordedAgents` | 2 | 0 |
| `CloudDangerVerification.verifyLiveExposure` | 1 | 0 |
| `InspectionContractTruthVerification.verify` | 0 | 2 |
| `KillDropRoomVerification.check` | 1 | 0 |
| `LeaveFireDouseRecoveryVerification.between` | 1 | 0 |
| `ModelTaskRequestHandlerVerification.verify` | 1 | 0 |
| `MultiplexedServerBridgeVerification.pollBridgeResponse` | 1 | 0 |
| `MultiplexedServerBridgeVerification.verifyTerminalReplaySurvivesDisconnectRevision` | 1 | 0 |
| `ServerActionExecutorVerification.verifyConcurrentChatKeepsItsOwnTerminalPublication` | 9 | 0 |
