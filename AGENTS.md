# Working on Mineagen

This file is for agents working on the codebase. The in-game agent's own instructions live in `coordinator/config/minecraft-agent/AGENTS.md`.

## Current goal

The goal right now is for one AI agent to beat Minecraft from scratch: start with an empty inventory in a new random world and kill the Ender Dragon on its own, in a reasonable time. Every change should move that forward or keep it from going backward. [docs/goal-progress.md](docs/goal-progress.md) says how progress is measured and has the latest numbers. Read it before you pick work, and add to its status table when a full-game round finishes.

## Report to the owner in game terms

Every status update, summary and result you give the project owner says, in plain words:

- what the bot did wrong in the game;
- what you changed, described as behaviour ("it now steps back from lava when a mob is near"), not as files or branches;
- how it played before and after, as counts: "died in lava 3 of 3 times before, 0 of 3 after";
- whether that difference is big enough to trust, or needs more runs.

When you mention a project label, branch, commit, test or tool name, say what it means in the same sentence. Short labels such as round names belong in handoffs between agents.

## Private details stay off the repository

This repository is public. Every push is public at once, and deleting a line later does not take it back.

Never put any of these in a file, a commit message, a branch name, or a pull request title, description or comment:

- home-folder paths;
- account or user names;
- hostnames, machine names and IP addresses;
- email addresses;
- usage or billing figures from your accounts, such as remaining limits or bills (benchmark results, such as tokens per task, are fine);
- game recordings and run records;
- keys, tokens and other credentials.

Refer to a file by its path in the repository, such as `coordinator/src/dynamic-main.mjs`. Refer to a machine by what it does, such as "the test machine" or "a Windows PC", never by its name.

Personal tests, runs and recordings live outside the checkout, in the folder named by `ARENA_PRIVATE_INPUTS`. Never add them to the repository.

Commit with your GitHub no-reply address, the `users.noreply.github.com` one shown in your GitHub email settings: `git config user.email <that address>`.

Turn on the commit hooks once per clone:

```bash
git config core.hooksPath scripts/hooks
```

The hooks run the publication gate, `scripts/check-public-tree.mjs`, on what you stage, on each commit's message and emails, and on every branch, tag and commit you push (a branch delete always goes through, so a leaked name can be removed). CI runs the same gate on the whole tree and on the pull request title, description, branch name and every commit's message and emails; any finding fails `Coordinator (Linux)`.

- Before you push, run `node scripts/check-public-tree.mjs --tracked` to scan the tracked files CI scans.
- Nothing local scans pull request text, and CI reads it only after it is public. Write each title, description and comment to a file and run `node scripts/check-public-tree.mjs --text <file>` before `gh pr create`, before editing a description and before posting a comment. GitHub keeps a description's edit history.
- Bring a branch up to date with a local `git merge origin/main` and push it. A commit GitHub makes on the branch (the Update branch button, `gh pr update-branch`) carries the merging account's email and fails CI. Squash merges to `main` carry that email too; only the owner's "Keep my email addresses private" setting changes it.

When the gate flags a line:

- A private detail: remove it. For a commit message, reword it with `git commit --amend` before you push. If it was already pushed, removing it does not unpublish it: tell the owner.
- A false positive in a file: add an exemption to `scripts/public-tree-exemptions.json` with the file, the rule, the SHA-256 of the line's text (without its line ending) and a reason. The exemption matches only that exact line.
- A false positive in a commit message or pull request text: reword it. Text has no exemptions.
- A `REVIEW` finding fails like a `FAIL`. Reword the line, or exempt it in a file when the word is ordinary software terminology.

## Set up a checkout

In every new clone or worktree, run `node scripts/doctor.mjs`. It prints one line per check (Node, Java 25 on `JAVA_HOME`, `libs/*.jar`, `coordinator/node_modules`, hooks, server template, `ARENA_PRIVATE_INPUTS`, slot locks, memory) with the command that fixes each failure.

- `node scripts/doctor.mjs --fix` copies `libs/*.jar` and `coordinator/node_modules` from the main worktree (`--from DIR` names another) and sets the hooks. A copied `node_modules` works; a symlinked one breaks tests.
- Add `--accept-minecraft-eula` when the machine owner accepts the Minecraft EULA: it prepares the shared headless server template with `scripts/prepare-server-template.mjs` (Node, any OS). `scripts/prepare-headless-server-template.ps1` is the PowerShell version for Windows.
- `eval "$(node scripts/doctor.mjs --env)"` exports `JAVA_HOME` and `ARENA_HEADLESS_SERVER_TEMPLATE`. Exports last only for that shell, so put it at the start of each command that runs a live fixture.
- Set `ARENA_PRIVATE_INPUTS` to the private archive root. Recordings load from that root when it holds `coordinator/`, otherwise from its one subfolder holding `rundata-manifest.json`.

## Where things live

- Mod: `src/main/java/dev/agaminggod/mineagen/`; client UI: `src/client/java/dev/agaminggod/mineagen/`.
- Coordinator: `coordinator/src/dynamic-main.mjs` starts the Node runtime.
- Bridge: `src/main/java/dev/agaminggod/mineagen/server/bridge/MultiplexedServerBridge.java` and `coordinator/src/protocol-v2.mjs`.
- In-game agent instructions: `coordinator/config/minecraft-agent/AGENTS.md` and its `.codex/skills/minecraft-control/` directory.
- Tests: `src/test/java/`, target-specific `src/compat/`, and `coordinator/test/`.
- Scripts: `scripts/`; gameplay edit loop: `scripts/quality/README.md#edit-loop`.

## Testing a change

Write a test card before a test runs, run the zero-call checks first, start at the stage of the game the change touches, and let the batch stop at its verdict. [How to test a change](scripts/quality/README.md#how-to-test-a-change) gives the steps, each stage's command and cost, and how to read the verdict.

- Play practice rooms in batches with `scripts/quality/room-batch.mjs` on boat machines (`--pool boat`) or the Windows PCs (`--pool windows`).
- On boat, starts are scarce and idle machines bill in full. Reuse the warm pool, keep it to its warm set by draining idle extras, and delete any extra machine you created when your work is done.
- Before you delete or loosen a test, look for it in [docs/good-tests.md](docs/good-tests.md). Tests on that list have caught real mistakes: keep them.
- Judge an A/B by the card's verdict, counting only valid runs. INVALID, lost and unknown are never a pass.

## Waiting for a job

Never wait with a fixed `sleep`. For a background job, use a fresh log and have the wrapper record the command's exit code. A build can print “passed” for one check and fail later. Run this in the launching shell, substituting your command for the example.

```sh
dir=$(mktemp -d) || exit 1
job=${dir##*/}
log="$dir/job.log"
(
  status=0
  node --test scripts/tests/wait-for.test.mjs || status=$?
  printf '\nwait-for-exit %s %s\n' "$job" "$status"
  exit "$status"
) >"$log" 2>&1 &
pid=$!
node scripts/wait-for.mjs "$log" --job "$job" --pid "$pid"
```

The waiter checks the last line after the wrapper ends. Only the exact job ID and exit code 0 count as success. Exit 1 means failure or missing evidence. On 3, repeat only the last command. On 4 the wait itself failed and the result is unknown. Add `--boat ID` to watch a remote job using its remote log path, job ID and wrapper PID. Use the shell's `wait "$pid"` in the launching shell when you need the original exit code.

For readiness, use `--match '^Server ready$'` alone or add `--pid "$pid" --signal` to detect an early crash. With a PID and no `--signal`, a match must be on the last line after exit. An optional `--fail REGEX` takes priority anywhere in the log. Patterns only confirm log text and cannot prove a successful exit.

## Keeping run evidence

- Use the shared server template for practice rooms. For a private runner that needs a copy, remove the installation files once shutdown is confirmed. Keep the tested mod, settings, world evidence, scores, logs and recordings. Use `ARENA_HEADLESS_KEEP_INSTALL=1` only when the installation itself is needed.
- Read archived journals directly or extract them to temporary storage for the analysis. Keep the archive and the findings. Remove temporary extracts and transport copies after verifying the originals and the transfer.
- Generate human review sheets only when someone will read them (`--spot-check N`). Keep the graded results.

## Debugging gameplay

After the final edit, await checks and read their exit status before committing or marking a PR ready. Stop command sequences on the first failed check.

- Start with the [Edit loop](scripts/quality/README.md#edit-loop); use its selected incident, not the full matrix, while editing.
- Obtain counts from the scorer's unique terminal receipts and execution evidence. Raw text search locates evidence only.
- A missing/corrupt sidecar or damage counter is unknown evidence, not a safe pass.
- Use the production coordinator acceptance path for interruption behavior; body-only fixtures diagnose mechanics.
- Run the broader product gate when the candidate is ready; preserve its seed, caller and artifact identities.
- End every gameplay brief with a friction entry in the private archive, using the [friction format](docs/gameplay-friction/README.md) (see Gameplay friction log below).

## Technical catalogue in every pull request

We are building a catalogue of the hard technical problems in this project and how they were solved, for a YouTube deep-dive into how it works. Every pull request description includes benchmarks and numbers for its changes where they exist. When a pull request solves a genuinely hard problem, add a `## Technical catalogue` section with one entry per problem:

- **Problem:** what went wrong, in plain words a viewer would follow.
- **Solution:** what we built, in one or two sentences.
- **Result:** before and after numbers (tokens, cost, time, latency, success rate, damage, and so on). Say whether each number was measured or estimated, and roughly how.

Keep entries short and video-ready, without code-level detail. Skip routine fixes and anything without a real result to report.

Also write the entries to a new file, `docs/technical-catalogue/<pr>-<slug>.md` (`<pr>` is the pull request number, `<slug>` a few words of its title), under a `#` heading naming the pull request. Use one file per pull request and never edit another pull request's file, so two branches never conflict there.

## Minecraft 26.x targets

The mod builds for 26.1.x, 26.2, 26.3 and 26.4.x from one tree (`-Pmc=<target>`, default 26.3; [DEVELOPMENT.md](DEVELOPMENT.md#building-for-another-minecraft-26x-version) has the build table). Shared code reaches a Minecraft API that differs between drops only through the per-target shims in `src/compat/<target>/`, with the same method added to every target. A mixin whose target differs goes in each target's compat mixin config. Before pushing a change that touches Minecraft APIs or mixins, compile all four targets and run `verifyMixinTargets` for each: `./gradlew -Pmc=26.2 classes testClasses verifyMixinTargets`, then the same with `26.1`, `26.3` and `26.4`.

Use `assemble` for a playable JAR, the command above to compile and check mixin targets, or a named check such as `verifyCore` while editing. For the full Java checks, run `build verifyMixinTargets` and add `verifyPovPorts` on 26.1 and 26.2. `build` includes `check`.

## Gameplay friction log

[docs/gameplay-friction/README.md](docs/gameplay-friction/README.md) gives the entry format and where each pull request's friction entry and per-run evidence go in the private archive. Run records and recordings stay in that archive; reusable authored fixtures go in the repository. Report the results with their numbers in the pull request, and keep archive paths out of it.
