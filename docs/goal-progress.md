# Goal: beat Minecraft from scratch

## The goal

One AI agent starts with an empty inventory in a newly generated random world and kills the Ender Dragon in Survival on its own, in a reasonable time. For now, a reasonable time means inside the 3-hour window that full-game rounds use.

Every change should move this goal forward, or keep it from going backward. When you pick between two pieces of work, pick the one that gets a fresh-world agent further along the route below.

## How progress is measured

A full game is a fresh world with an empty inventory, run with GPT-6.1 Sol at low reasoning through the Codex provider. Each round plays the same 8 numbered seeds for up to 180 minutes, so rounds can be compared. Fixed seeds stand in for random worlds until the route holds on all of them.

The route, in order:

1. Iron pickaxe
2. Shield
3. Buckets
4. Flint and steel
5. Water bucket
6. Lava seen
7. Portal lit
8. In the Nether
9. Fortress found
10. Blaze rods
11. Ender pearls
12. Eyes of ender
13. Stronghold found
14. End entered
15. Dragon dead

Staged starts begin a game partway along the route, for example already in the End or holding twelve eyes. They test late steps without paying for a full game. A staged pass does not count as beating the game.

Counts come from each game's milestone timeline and death records. A missing record counts as unknown, not as a pass.

## Status of full rounds (last round 2026-12-24)

A 4-game round ran on 24 Dec at midday, on main as of #598, and a 4-game nightly round on 23 Dec, on main as of #579. Two 4-game nightly rounds ran on 22 Dec, first on main as of #516 and then in the evening on main as of #575. Two earlier rounds ran on 20 Dec, on main as of #455 and #458. Before those, a round ran on 6 Dec (issue #346). Shorter games and save-point games played between 19 Nov and 6 Dec are in [Evidence since 19 Nov](#evidence-since-19-nov); they do not add rows to this table.

Full games from a fresh world:

| Round | Date | Games | In the Nether | Median minutes to the Nether (games that got there) | Fortress found | Ender pearls | Blaze rods | Deaths per game |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| 2 | 2026-11-13 | 8 | 3 | 122 | 1 | 0 | 0 | 3.0 |
| 4 | 2026-11-14 | 8 | 3 | 74 | 1 | 1 | 0 | 2.6 |
| 5 | 2026-11-14 | 8 | 6 | 54 | 1 | 0 | 0 | 2.5 |
| 6 | 2026-11-15 | 6 | 4 | 122 | 1 | 1 | 0 | 2.2 |
| CP2r, instincts off | 2026-11-19 | 8 | 2 | 60 | 0 | 0 | 0 | 1.4 |
| CP2r, instincts on | 2026-11-19 | 8 | 3 | 56 | 1 | 1 | 0 | 1.4 |
| #346 A, before the 6 Dec fixes, low effort | 2026-12-06 | 8 | 1 | 139 | 1 | 0 | 1 | 2.1 |
| #346 B, after the fixes, low effort | 2026-12-06 | 8 | 0 | | 0 | 1 | 0 | 2.4 |
| #346 C, after the fixes, medium effort | 2026-12-06 | 8 | 2 | 136 | 1 | 0 | 1 | 3.6 |
| 20 Dec, main as of #455, low effort, at 180 minutes | 2026-12-20 | 10 | 4 | 104 | 3 | 1 | 2 | 1.7 |
| 20 Dec evening, main as of #458, low effort, at 180 minutes, 6 valid of 10 | 2026-12-20 | 6 | 4 | 166 | 1 | 0 | 1 | 1.0 |
| 22 Dec nightly, main as of #516, low effort, at 180 minutes, 4 valid of 4 | 2026-12-22 | 4 | 1 | 132 | 0 | 0 | 0 | 0.8 |
| 22 Dec evening nightly, main as of #575, low effort, at 180 minutes, 2 valid of 4 (2 excluded for slow model responses) | 2026-12-22 | 2 | 1 | 95.7 | 0 | 0 | 0 | 1.5 |
| 23 Dec nightly, main as of #579, low effort, at 180 minutes, 3 valid of 4 (1 excluded for slow model responses) | 2026-12-23 | 3 | 3 | 118 | 1 | 3 | 0 | 1.3 |
| 24 Dec, first comparison, earlier build, stopped near 172 minutes | 2026-12-24 | 2 | 0 | | 0 | 0 | 0 | 1.5 |
| 24 Dec, first comparison, revised build, stopped near 172 minutes, 1 valid of 2 | 2026-12-24 | 1 | 0 | | 0 | 0 | 0 | 2.0 |
| 24 Dec, second comparison, earlier build, 180 minutes | 2026-12-24 | 2 | 0 | | 0 | 0 | 0 | 2.5 |
| 24 Dec, second comparison, revised build, 180 minutes | 2026-12-24 | 2 | 2 | 122.3 | 1 | 0 | 0 | 1.0 |
| 24 Dec midday, main as of #598, low effort, at 180 minutes, 4 valid of 4 | 2026-12-24 | 4 | 2 | 120 | 1 | 1 | 0 | 1.0 |

On 24 Dec each comparison used two new random worlds. Both sides started empty on each seed with GPT-6.2 Sol at low effort and the same launch fix. The first comparison reached its shared call limit early. One revised game crossed into the Nether but failed the model response time check. The only eligible pair had no crossing.

In the second comparison the revised bot entered at minutes 76 and 168. One found a fortress by minute 122. Neither got a rod. Deaths fell from five to two. The two paired wins on Nether entry are inconclusive (two-sided sign test p = 0.50). The table uses recorded inventory, dimension, advancement and death milestones. One earlier game had a twelve-second sampling gap. Both revised games omitted the start time of a respawn. No pair met the stricter standard for continuous action timing.

A separate 48-minute check on a later revision measured buckets. The earlier bot made one in both worlds. The revised bot had just loaded iron into a furnace at the cutoff in its only game with normal model response times. It still had no bucket. That game also lacked a respawn start time. The second revised game had slow model responses. The shorter check is outside the table. These comparisons used different revisions and seeds, and none tested the final set of changes together.

Round 3 changed the test tooling and played no games. Round 6 dropped the two seeds that had not reached the Nether in rounds 4 or 5. Every game in rounds 4 to 6 got the iron pickaxe and the shield. The median time to the iron pickaxe was 8 minutes in round 5. Single-seed experiments after round 6 and games started from a Nether save point are not in this table.

The two CP2r rows (checkpoint 2, rerun) are one round in two arms on the same 8 seeds, with GPT-6.2 Sol at low reasoning and 90-minute games, so they are not comparable to the 180-minute rounds above. The arms differ only in the opt-in instincts (`MINEAGEN_INSTINCTS=instincts`). No gap between them passes the noise rule in [How testing works](#how-testing-works): the biggest, 2 against 3 games in the Nether, has p = 1.0. The instincts arm killed more hostile mobs (29 against 17) and made about 14% more model calls. Every game got the iron pickaxe.

The three #346 rows are one round in three arms with GPT-6.2 Sol and 180-minute games, all three on each of 8 fresh random worlds, not the 8 round seeds above. A is the code from before the 18 fixes of 6 Dec, B is main after them, and C is the same main at medium instead of low reasoning effort. No gap passes the noise rule: C against B is 2 against 0 games in the Nether, p = 0.47. Two cautions. First, half the games (4 per arm) ran on a model sign-in that was overloaded that day: 21 to 55% of its model turns timed out and a decision took about 10 seconds instead of 2 to 3, and none of those 12 games reached the Nether. Read those games as a slow model, not as the bot's ceiling. On the other sign-in alone the Nether counts are A 1 of 4, B 0 of 4, C 2 of 4. Second, one world started next to a pillager outpost and gave 32 of the 65 deaths. The wall in this round was the portal: 14 of 24 games had flint and steel, often by minute 25 to 85, and only 3 went through a portal. Medium effort used about 1.7 times the output tokens of low and took about 0.9 seconds longer per decision.

The 20 Dec row is 10 games on 10 fresh random worlds with GPT-6.2 Sol at low reasoning and 180-minute games, each set to stop early once 7 blaze rods were home in the Overworld. None stopped early: 0 of 10 brought 7 rods home. Every game got an iron pickaxe, a bucket and flint and steel, by minute 13 to 51, 16 to 53 and 21 to 70. 5 of 10 lit a portal, at minutes 46 to 165, and 4 went through. Both games that got blaze rods held 4 and died in the Nether holding them; neither brought a rod home. The table's 1 ender pearl game is one of those two: it picked up 2 pearls in the Nether at minute 135, 9 minutes before its rods at 144. Of the 17 deaths, 3 came about 15 seconds in, at the start position, and 14 later in play: 11 in the Overworld and 3 in the Nether. The model refused 0 calls. Against #346 B, the same effort on the main of its day, the Nether count is 4 of 10 against 0 of 8, p = 0.09, which does not pass the noise rule, and the #346 sign-in caution above applies: B was 0 of 4 on the good sign-in. A second caution: 4 of the 10 games started at y 0 inside stone, against 0 of 13 earlier fresh-world games on main. 3 of them died there about 15 seconds in and the 4th dug out. Those 4 games lit a portal 3 times; the other 6 lit 2. A start-up fault is being fixed separately.

The 20 Dec evening row is a second round of 10 games, set up the same way, on main with the start-up fix (#458). The row counts only the 6 valid games. The other 4 are invalid for a slow model, by the scorer's rule. 3 of them had a median answer of 6.3 to 6.6 seconds, over the 6-second limit. The 4th had 7 of its 18 ten-minute windows slow. All 10 games used the same model sign-in and started within 21 seconds of each other. The slow windows were spread from minute 30 to minute 160, and none was slow in more than 4 games. The 6 valid games had a median answer of 4.6 to 5.3 seconds. 0 of 10 brought 7 rods home. In the 6 valid games:

- Every game got an iron pickaxe, a bucket and flint and steel, by minute 12 to 34, 30 to 109 and 36 to 111.
- 5 lit a portal, at minutes 68 to 157, and 4 went through, at minutes 142 to 176.
- The one game that got a blaze rod held 1, at minute 174, and was killed by a blaze in the Nether a minute later.
- There were 6 deaths: 5 in the Overworld and 1 in the Nether.

The start-up fix held in all 10 games. Every game started on the surface, at y 64 to 84, with 0 games inside stone and 0 deaths in the first minute, against 4 games at y 0 in the afternoon round. Against the afternoon round, the Nether count is 4 of 6 against 4 of 10, p = 0.61, and the fortress count is 1 of 6 against 3 of 10, p = 1.0. Neither passes the noise rule. Counting all 10 games as played, 8 lit a portal, 7 reached the Nether, 2 found a fortress and 2 got 1 blaze rod each. The model refused 0 calls.

The first nightly round on 22 Dec had 4 games on 4 fresh random worlds with GPT-6.2 Sol at low reasoning and 180-minute games, with no early stop. All 4 were valid, and none was slow by the scorer's rule: the median answer was 4.5 to 5.0 seconds. In those 4 games:

- Every game got an iron pickaxe, a bucket and flint and steel, by minute 15 to 31, 18 to 51 and 35 to 51.
- 2 lit a portal, at minutes 128 and 141, and 1 went through, at minute 132. The other 2 held flint and steel for about two hours without lighting a portal.
- There were 3 deaths: a 37-block fall and a zombie in the Overworld, and a fall in the Nether 5 minutes after the one game went through; that game lost its diamond pickaxe and iron armour there.

No gap passes the noise rule; the closest is the portal, 2 of 4 against 5 of 6 in the evening round, p = 0.50. With 4 games the Nether count could not pass against either round: the most extreme results, 4 of 4 against the afternoon's 4 of 10 or 0 of 4 against the evening's 4 of 6, give p = 0.08. Against the 20 Dec afternoon round, the Nether count is 1 of 4 against 4 of 10, p = 1.0; against the evening round, 1 of 4 against 4 of 6, p = 0.52. The model refused 0 calls.

The 23 Dec nightly round had 4 games on 4 fresh random worlds, set up like the 22 Dec rounds. One is invalid for a slow model: its median answer took 7.5 seconds. In the 3 valid games:

- Every game got an iron pickaxe, a bucket and flint and steel, by minute 32 to 59, 54 to 65 and 55 to 67.
- All 3 lit a portal and went through, at minutes 65, 118 and 153. One found a fortress, at minute 163. None got a blaze rod.
- All 3 got an ender pearl, at minutes 74, 128 and 156.
- There were 4 deaths: a creeper in the Overworld, and two in lava and one fall in the Nether.

The 24 Dec midday round had 4 games on 4 fresh random worlds, set up the same way. All 4 were valid:

- Every game got an iron pickaxe, a bucket and flint and steel, by minute 15 to 28, 15 to 31 and 22 to 31.
- All 4 lit a portal, at minutes 40 to 96, and 2 went through, at minutes 105 and 135. One found a fortress, at minute 165, and got an ender pearl. None got a blaze rod.
- There were 4 deaths: a witch, a skeleton's arrow and a drowning in the Overworld, and a fall in the Nether.

Against the four rounds of 20 and 22 Dec, one gap passes the noise rule: ender pearls on 23 Dec, 3 of 3 games against 1 of 10 (p = 0.014), 0 of 6 (p = 0.012) and 0 of 4 (p = 0.029); against the 22 Dec evening round's 0 of 2 it does not (p = 0.10). Read it with care: it is one gap out of many looked at, on 3 games, and the 24 Dec midday round got pearls in only 1 of 4. What caused it is not known. No gap in the portal, Nether, fortress or blaze rod counts passes, and none of the 24 Dec midday round's gaps does.

Where things stand:

- **Furthest from scratch:** blaze rods: 4 rods each in 2 of the 10 games on 20 Dec, at 108 and 144 minutes, none home at 180 minutes. On 6 Dec, one rod each in 2 of 24 games, both at about 170 minutes. None of the games counted on 22, 23 and 24 Dec got a rod. No fresh-world game has yet got eyes of ender, the stronghold, the End or the dragon.
- **Late game, staged:** the agent has killed the dragon from a start already in the End twice: on 2026-10-26 in 44 minutes, on older code, and on 2026-11-14 in 7 minutes. On 2026-11-14 it also entered the End once, in 11 minutes, from a start holding twelve eyes.
- **Biggest walls:** reaching the Nether reliably (one seed has never got there in three rounds), then finding a fortress and getting blaze rods once there.
- **Deaths:** about 2.6 per game. The 30 games in rounds 2 to 6 had 78 deaths: skeleton arrows (29), zombies (13), lava (10, all after the agent had reached the Nether), Drowned mobs (5), creepers (4), spiders (4), fire (3), endermen (3), wither skeletons (2), drowning (2), one piglin, one hoglin and one fall onto a stalagmite. None is unknown: a recount on 2026-11-21 read each death's server receipt. The first count had 14 as other or unknown, 8 of them named causes outside its list and 6 deaths the round record saw only as a death counter step.

## Evidence since 19 Nov

Written 23 Nov 2026 (SGT). None of this is a status-table row: none of these games was a 180-minute round from scratch on the 8 round seeds. Counts only.

### From scratch, cut short (22 Nov 2026)

16 games from a fresh world on main as of 22 Nov, with GPT-6.2 Sol at low reasoning and the instincts on. Each was planned for 90 minutes, and all 16 were stopped after 24 to 27 minutes when the model allowance ran out. The stop is censoring, not a wall: it says nothing about how far a game would have got. In 3 games the model made no call in the last 3 to 7 minutes before the stop.

| Milestone | Games that got it (of 16) | Median minutes (games that got it) |
|---|---:|---:|
| Wood | 15 | 0.5 |
| Stone pickaxe | 15 | 2.3 |
| Furnace | 15 | 4.1 |
| Iron ingot | 14 | 12.2 |
| Iron pickaxe | 14 | 13.6 |
| Bucket | 13 | 15.7 |
| Flint and steel | 11 | 20.2 |
| Cooked food | 8 | 18.3 |
| Obsidian, diamond, iron armour, the Nether and beyond | 0 | |

The one game with no wood died twice and never held a log. There were 14 deaths in the 16 games, in 8 of them: skeleton arrows 7, zombies 5 (one a husk), drowning 1, fire 1.

### Save-point starts: checkpoint round 2 (22 Nov 2026)

156 games from save points on four versions, 39 each: main as of 21 Nov, and main with one of three changes (a longer conversation memory, a tool that lets the model pick its response at key moments, and truer cave costs). Each version played 18 starts in the Nether, 12 beside a lava pool with buckets and flint and steel to cast a portal, and 9 holding eyes of ender, with GPT-6.2 Sol at low reasoning. Games were planned at 90 minutes; 95 played the full 90 and 61 were cut at 37 to 86 minutes.

- **Nether and portal starts, pooled (30 per version):** main found a fortress in 20 of 30 and got blaze rods in 5 of 30. The other versions found a fortress in 18 to 20 of 30 and got rods in 0, 7 and 9 of 30. No version differs from main by the noise rule; the closest, 0 of 30 rods, has p = 0.052.
- **Eyes starts:** main reached the stronghold in 4 of 9 games and the End in 3 of 9. No game on any version killed the dragon: 0 of 36.
- **Deaths:** 255 in the 156 games. Lava caused 73, the most of any cause; then arrows 39, falls 28, fire 26, piglins 25 and wither 25.

### Practice rooms from merges since 19 Nov

The biggest measured gains, each against main before the change. These are rooms, not games.

- **Following eyes of ender (#88):** reached the stronghold from 250 blocks 6/20 -> 17/20 and from a lake start 0/20 -> 16/20; eyes lost per throw 0.83 -> 0.29; ran out of eyes 8 times -> 0.
- **Casting a portal (#74):** 53 of 180 -> 75 of 179 valid runs over 18 rooms; one far start 0/10 -> 8/10. Lava-room runs with a death rose 13/100 -> 20/99, which the noise rule calls no change (p = 0.19); watch it.
- **Iron armour (#122):** makes and wears an iron chestplate and boots after the iron kit, 0/26 -> 19/25.
- **Holding a blaze spawner (#89):** alive with a blaze killed and a rod picked up 10/40 -> 24/40; deaths 26 -> 16.
- **Fighting blazes (#93):** walls in on the spot to heal; alive with a kill and a rod 7/40 -> 18/40; deaths 33 -> 14.
- **The first night (#117):** stays off the surface and open ground at night without full iron; alive after mining at dusk 10/16 -> 18/18; deaths on the iron-kit route over the first night 24 -> 5, though the iron kit now comes later because the bot waits out the night.
- **A mob blocking the climb out of a cave (#111):** stands its ground, then climbs; deaths 14/30 -> 4/30.
- **Fight or flee (#77):** pillars up from a creeper 1/10 -> 10/10, backs off a spawner 0/10 -> 10/10, walks to cover behind its shield 0/15 -> 15/15.
- **A mob round a blind corner (#124):** zombie killed 0/18 -> 12/12; damage taken 90 -> 36 HP.
- **The first tools (#108):** takes cobblestone from a village in sight instead of digging down; stone pickaxe from an oak-tree start near a village 0/10 -> 10/10.
- **Ore (#105, #119):** mines ore under its own feet 0/10 -> 10/10; goes back to iron it has already seen; in a recorded cave case it got the iron 0/5 -> 5/5, in about 43 s.
- **Water (#83, #125):** ducks out from under a ceiling into open water and rises instead of taking drowning damage 0/10 -> 10/10; wades up a 15-step flooded stair 0/10 -> 10/10.

### Not yet measured

- No full round from scratch has run on current main. The save-point round ran on main from before every change listed above, and the 16 short games ran before #74, #89, #93, #111, #117, #119, #122, #124 and #125, so the games do not show those changes.
- No game since 19 Nov has played long enough from scratch to test obsidian, the Nether or beyond.
- The next full round waits for the model allowance to reset.

## How testing works

Changes are tested in four tiers, from fastest to slowest:

1. **Decision tests**: automated checks that one decision comes out right, such as which block to step on or when to raise the shield. They run on every change.
2. **Practice rooms**: a few minutes of real play in a small staged situation, such as lava beside the path or an enderman out of reach, with no model calls. A change plays the same rooms with and without it, and the counts are compared. Every gameplay change runs them.
3. **Checkpoint runs**: games with the model from a save point partway along the route, run overnight. They test what rooms cannot, such as what the model decides.
4. **Full games from scratch**: the status table above, the scoreboard for the goal.

A room or a game can come out differently with no code change, so each result is a count over repeats, and one noise rule says when a gap is real: a difference counts only when Fisher's exact test, two-sided, gives p < 0.05 over valid runs (INVALID, lost and unknown runs never count), with at least 10 runs per side for new practice-room measurements. When many rooms are compared at once, each room's p is Holm-adjusted, and pooled target and guard tests judge a small gain spread over many rooms (see [Practice-room benchmark](../scripts/quality/README.md#practice-room-benchmark)). The rule covers pass counts; paired benchmark and reflex verdicts keep their own rules in the testing README. At 10 a side, 0 of 10 against 5 of 10 clears it and 5 of 10 against 8 of 10 does not. A games round plays 8 seeds a side, so it takes a gap of about 5 seeds (0 of 8 against 5 of 8 is p = 0.03; 0 of 8 against 4 of 8 is p = 0.08). A room that did not play properly is invalid and is played again, and a game with a missing record is unknown; neither counts as a pass. The commands for each tier are in [Which test to run](../scripts/quality/README.md#which-test-to-run).

## Practice rooms on 2026-11-21

Four gameplay changes merged today, each measured in practice rooms against the code before it. These are rooms, not full games, so they do not count toward the status table.

| Change | Room | Before | After |
|---|---|---|---|
| Lava safety (#35) | lava at the bot's own level | died in lava 9 of 9 | 0 of 9 |
| End breath escape (#36) | dragon breath in the End | lost 18 to 30 HP in each of 23 rooms, 2 deaths | 0 HP lost, 0 deaths in 28 of 28 |
| Unreachable enderman (#39; its switch is on by default since 21 Nov) | an enderman the bot cannot reach | killed it 0 of 5 | 5 of 5 with the switch on |
| Shield on a drawn bow (#30) | a skeleton shooting from 4 to 10 blocks | shield stopped 67% of the arrow damage | 81% (24 cases each) |

The first three gaps pass the noise rule (died in lava 9 of 9 against 0 of 9, lost health to breath 23 of 23 against 0 of 28, killed the enderman 0 of 5 against 5 of 5; all p < 0.01). The shield result is a share of arrow damage, not a pass count, so the rule does not apply to it directly: the gain held in 18 of 24 paired cases but is about 3 points either way, and it showed no gain at 10 blocks.

## Keeping this page current

Run records and recordings stay in the private archive named by `ARENA_PRIVATE_INPUTS`, never in this repository. After a full-game round, add a row to the status table with counts only: no seeds, paths, machine names or costs. Change the goal itself only when the project owner does.
