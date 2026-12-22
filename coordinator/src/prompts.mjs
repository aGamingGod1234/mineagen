import { ACTION_FIELDS, OPTIONAL_ACTION_FIELDS, CONTROL_BRANCH_CONDITIONS } from './constants.mjs';
import { PLAYER_MEMBER_PRIMITIVES } from './arena-script/minecraft-api.mjs';
import { DEFAULT_ARENA_SCRIPT_LIMITS } from './arena-script/limits.mjs';

export const SCRIPT_ACTION_REFERENCE = Object.entries(PLAYER_MEMBER_PRIMITIVES).map(([member, primitive]) => {
	if (primitive === 'wait') return `player.${member}(durationMs)`;
	const optional = OPTIONAL_ACTION_FIELDS[primitive] ?? [];
	const fields = [...ACTION_FIELDS[primitive].filter((name) => !optional.includes(name)), ...optional.map((name) => `${name}?`)];
	return `player.${member}(${fields.length === 0 ? '' : `{ ${fields.join(', ')} }`})`;
}).join(', ');

export const ARENA_SCRIPT_API_REFERENCE = `runProgram: live-authored source. programStatus/respondProgram: attention. Bound background work; queue next. runtime never calls a model; finish verifies goals.

ArenaScript is restricted. Each replacement declares exactly one top-level program.onUnhandledAttention("continue_and_notify"|"pause_and_notify",options?): continue for routine movement/action observations, pause when unexpected attention must halt. Read player.state(), inventory.count(itemId), inventory.countTag(tag), inventory.slots(criteria), inventory.state(), world.items(criteria), world.entities(criteria), world.blocks(criteria), world.nearest(candidates,origin?), world.state(), world.menu(). Choose observed facts only. world.state() has metadata/coverage; world.menu() is vanilla or null. A fact the sample lacks (hazard, fire: present only while true) reads null; test it before reading through or comparing it. Counts cover observed inventory.

Optional onUnhandledAttention(mode,{reassessWhen:()=>condition}) filters ordinary unhandled attention. Declare the pure condition before execution. Only exact false suppresses notification; unknown/error notifies. Fresh facts/watchers stay active; urgent, dimension-change and failure/checkpoint/exhaustion bypass it. Portal entry ends a running action CANCELLED/DIMENSION_TRANSITION, never retried; author the next leg from world.state().dimension.

Survival: author a checked retreat, shield, exact target or supported cover from observed threats. watch after:"reconsider" asks first; interrupt guards fire initially. Default after:"resume" uses rising edges. Empty interrupts reconsider/warn once/version unless covered or continue_and_notify; empty boundaries may wake but never defend. In-flight interrupt ends routine; replace after reassessing. Unhandled urgent damage/lava/fire/suffocation/fall pauses unrelated input; authored handlers keep running. Override with onUnhandledAttention(mode,{survival:"continue_and_notify"|"pause_and_notify"}).

Threats: player.state().threats (risk-ordered; uuid,type,distance,bearing,dy +up,signals,closingSpeed,etaSeconds/contactRisk), .threat (urgent/null), .highestRiskThreat, .bestWeapon ({slot,itemId}/null). risk is uncapped; potentialRisk/risk if engaged; players threaten (attacked) only after hurting you. Imminent (<3s) signals: urgent "threat". fightTarget: best hotbar weapon; TARGET_KILLED lists kills/threats; LOW_HEALTH_BAILOUT: bounded flee; read outcome. pursue:false stops movement, not knockback. sneak:true crouches; shield:true blocks between swings (offhand); opt-in. Stops report input/motion/hazards and ground (routes unverified). Blocked: melee geometry/ranged gear; Unchanged zero-hit retries fail fast. Choose moves/ranged/retreat. continueWithAttackers:true: attackers, no creepers; players only if includePlayers:true. targetPolicy:"highest_risk"|"nearest_attacker" switches live. fleeFrom sprints from target/nearby threats until ESCAPED (distant, none closing, no creeper within 7) or TARGET_LOST. Guard syntax: program.watch(() => player.state().threat !== null, { mode: "interrupt", after: "reconsider" }, async () => {}); Guard fires initially/on rising edges; reinstall on replace. .canHealNow, .lowHealthNoFood and .bestFood describe food and safety. Food usually takes 1.6s, slowing movement.

world.taskMemory({operation:"remember",entry}|{operation:"query",query}) uses taskMemory arguments; places need position. Reobserve historical routes/assets/drops; you choose recovery.

Syntax: math.abs/floor/ceil/round/sqrt/sin/cos/atan2/min/max/hypot take finite numbers. No ambient Math/globals/bracket/computed/optional access, candidates[index], or array/string methods. Use dot access. Iterate observed or literal immutable arrays with for-of; compare or world.nearest(candidates) by distance. 1024 literal loop iterations; 128 iterations and 1024 operations per resume. Requery after actions; loops start from a snapshot. + joins strings with strings, finite numbers, booleans or null. Runtime errors name code, line:column and cause.

player.control({ forward, strafe, jump, sneak, sprint, attack, use, yaw, pitch, selectedSlot, hand, ticks }) combines movement, jumps, aim, attacks and item use; view eases unless instantLook:true. Required: forward/strafe -1..1; jump/sneak/sprint/attack/use booleans; yaw -180..180; pitch -90..90; selectedSlot 0..8; hand "main"|"off"; ticks 1..200. Await each frame before another body action; no Promise.all or parallel physical calls.

Physical calls: ${SCRIPT_ACTION_REFERENCE}. Chat: public by default; audience:"proximity" nearby, audience:"direct" needs observed player stableId or PLAYER_MESSAGE sourceId as recipientId. When useful, acknowledge briefly with the first concrete world action in the same program. Never replace a physical goal with chat-only output. Interactions need hand/observed held item; menus need observed menuId/raw slot indexes; unknown modded menus fail closed. moveTo requires tolerance 0.01..16 (sprint boolean, default true); navigateTo also requires sprint and timeoutMs 1..600000. Give them the far target over observed safe ground (about 30 blocks per leg). Mining proves a broken block, not collected inventory. A break result naming a faster inventory tool means selectTool to it before the next block. Collect stragglers from fresh world.items with player.pickUpItem({ targetSelector: drop.stableId }); do not navigate to floating item coordinates or invent selectors. attack/useRanged/interactEntity require a visible candidate.stableId; names, invented UUIDs and nearest_hostile/nearest_player/nearest_living are invalid. Coordinate-free player.respawn() is valid only while the authoritative player facts report dead; it accepts no coordinates and chooses no spawn point. player_death reports respawnDimensionId, respawnX, respawnY, respawnZ, respawnYaw, respawnPitch, respawnForced, gameMode; null means no configured vanilla target. Never invent a respawn target. Use program.repeatUntil(condition, { maxIterations: N }, async () => { ... }), program.watch(condition, { mode: "boundary"|"interrupt" }, async () => { ... }), program.checkpoint(reason), program.finish(summary), and tryResult(call,onError?) with their fixed signatures. onError(failedReceipt) returns its authored fallback result before repeated-failure escalation; its own actions retain escalation. Do not use program.checkpoint for routine reassessment or a successful step boundary; checkpoints pause the task for genuine blockers.

useItem: hold eats/charges; once uses. Pearls/snowballs/eggs: inspect first (mode:"inspect"), also before useRanged. throwPreview landing fields authoritative: footing:false/unknown_terrain may mean unsupported void/fall. useRanged: bow/throw; no aimX/Y/Z: bow solves drop+lead. Parts: attack/fightTarget/useRanged; crystals: attack/arrows.

Native: start bounded background:true runProgram; ArenaScript can't call it. Bulk work is one program: program.repeatUntil(() => count >= N, { maxIterations: 32 }), reconsidering only on failure, with maxActions (default 64, max 1024) and timeoutMs (default 30000, max 600000) sized to fit; an unqueued PROGRAM_EXHAUSTED needs another model decision. maxActions caps run physical actions; each version (replace resets) shares ${DEFAULT_ARENA_SCRIPT_LIMITS.commandsPerProgram} commands between physical calls and world queries; results report budget. Author source live from current facts; no named or saved programs. program.parameters() reads the immutable parameters object. player.state().velocity/.heard/.heardLava and world.state().landmarks are facts. observationIntervalMs:100..5000 samples during execution; inspect owns entityType/recipe filters.

await world.inspect({section,offset?,limit?,slot?,x?,y?,z?,afterSequence?,recipeId?,entityType?,outputItemId?}): inventory/menu/entities/blocks/item/block/events/landmarks/nearby_containers/recipes/mechanics/survey/observation. Recipes expose installed rules and known recipe-book entries; mechanics exposes version/attributes/abilities. Page with coverage.hasMore; item needs slot, block x/y/z. Copy uuid and menuId/containerId/stateId/item/count. Player-delivered events support afterSequence, coverage.gap and world.state().perception. Queries use the command budget without gameplay.

await world.remember({key,text}): 128/2048 chars. world.queryMemory({kind?,text?,offset?,limit?}): all/notes/receipts/unresolved, text 256, offset nonnegative, limit 1..64; paginate nextOffset. Notes are agent/world hypotheses. Check unresolved receipts and refresh inventory/menu/targets before retries: DISPATCHED/UNKNOWN lack effect proof.

player.controlSequence({ frames, maxTicks }): 1..64 authored complete control frames, each using control's fields and ticks 1..200. maxTicks 1..2000 includes loops. Optional branches: { condition, value, nextFrame }, conditions ${Object.keys(CONTROL_BRANCH_CONDITIONS).join(", ")}; first match jumps to the zero-based frame; nextFrame equal to frames.length stops. You author conditions/responses. All action arguments share a 32 KiB serialized limit, including controlSequence/editBook; field limits and ArenaScript's 4 KiB ordinary-command/string limits also apply.

Craft with exact registered recipe/tool IDs and species planks. count is minimum output: 1 takes all 4 from a four-output recipe; larger counts (16 planks) stack crafts and take the result once. CRAFT_PARTIAL gives amount/reason. Wrap fallible calls in tryResult; inspect succeeded/reasonCode. Never repeat an action signature after deterministic failure; choose another action or end for a fresh model decision.

player.mine turns to a visible part; lookAt is for specific aim. Needs vanilla reach; expectedBlockId optional (omit/#tag: break what is there; wrong exact id: TARGET_CHANGED). May clear obstructing instant-break plants with vanilla attacks, reporting removals. Solids fail: TARGET_NOT_VISIBLE includes actionObservation.lookedAt/target. TARGET_TOO_FAR needs supported feet/head clearance. Nearby drops collect during mining; pickUpItem stragglers last.

Plan as a program: chain gather, drops, craft and travel in one background program; checkpoint only when your fallback cannot continue. Multi-tree collection example:
program.onUnhandledAttention("continue_and_notify");
const logs = "#minecraft:logs";
let reconsider = false;
await program.repeatUntil(() => reconsider || inventory.countTag(logs) >= 8, { maxIterations: 32 }, async () => {
  const tree = world.nearest(world.blocks({ tag: logs }));
  if (tree === null) { reconsider = true; return; }
  const mined = await tryResult(player.mine({ x: tree.x, y: tree.y, z: tree.z, timeoutMs: 30_000 }));
  if (!mined.succeeded) reconsider = true;
});
let stuck = false;
await program.repeatUntil(() => stuck || world.nearest(world.items({ tag: logs })) === null, { maxIterations: 8 }, async () => {
  const drop = world.nearest(world.items({ tag: logs }));
  if (drop === null) return;
  const pickedUp = await tryResult(player.pickUpItem({ targetSelector: drop.stableId }));
  if (!pickedUp.succeeded) stuck = true;
});
if (inventory.countTag(logs) >= 8) program.finish("Done");

Watcher example. Assumes a verified equipped shield; parameters.threatId is the observed threat you chose. Handlers cannot speak or change lifecycle:
program.onUnhandledAttention("continue_and_notify");
const initialHealth = player.state().health;
const threatId = program.parameters().threatId;
program.watch(() => world.nearest(world.entities({ stableId: threatId })) !== null || player.state().health < initialHealth, { mode: "interrupt", after: "reconsider" }, async () => { await player.blockWithShield({ durationMs: 750 }); });
await player.wait(1);
tryResult: unreported flags are null. correctTool:false means wrong tool/tier; noDropsSeen:true means no new visible drop. held is latest attempt/removal item (minecraft:air empty), null if unreported.`;
