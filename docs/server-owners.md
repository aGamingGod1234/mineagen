# Running a server with Mineagen

For people who run a Minecraft server for others, on Linux or Windows. If you only play in your own world on Windows, the [quick start](../README.md#quick-start-windows-package) is easier.

## Set it up

You need Java 25, Node.js 22 or newer, and the Codex CLI or Claude Code on the computer that runs the server.

1. Install a [Fabric server](https://fabricmc.net/use/server/) for Minecraft 26.1.x, 26.2 or 26.3 with Fabric Loader 0.20.1 or newer. Start it once and accept the Minecraft EULA.
2. Put these into `mods`, each for your Minecraft version: Fabric API, Fabric Carpet and `mineagen-<version>+mc<minecraft>.jar`. For voice, add `mineagen-voice-<version>+mc<minecraft>.jar` and Simple Voice Chat.
3. Node.js from your system's packages or the nodejs.org installer is found by itself (`/usr/bin/node`, `/usr/local/bin/node`, `C:\Program Files\nodejs\node.exe`), as long as only the system can change it. On some older Debian systems the group `staff` may write into `/usr/local/bin`, so a Node.js there is passed over. For any other copy, such as one from nvm, give its full path: add `-Dmineagen.nodePath=/path/to/node` before `-jar` in your start command. Instead you can put Node.js into the server folder, so that `mineagen-runtime/runtime/toolchains/node/bin/node` exists (on Windows `mineagen-runtime\runtime\toolchains\node\node.exe`).
4. Sign in to the AI **as the system user that runs the server**: `codex login` or `claude auth login`. If the server runs as a service, it needs that user's home folder, and `codex` or `claude` must be on the service's `PATH`.
5. Start the server. It unpacks its AI side into `mineagen-runtime`. Give yourself operator rights with `op <your name>`, then type `/mineagen summon`.

**Friends don't need the mod.** They join with a plain Minecraft of the same version, see the agents as ordinary players with default skins, read what they say and answer them in chat. The control center, an agent's own view and its skin need Mineagen on the player's side. Giving tasks and summoning are for operators, with or without the mod. From Minecraft 26.3 on, a new server starts with its whitelist on: let a friend in with `whitelist add <name>`.

A player who does use Mineagen needs the same version as the server. A newer Mineagen can't join a server that still has 0.3.0-test.6 or older, so update the server first.

## Settings

The settings are in `mineagen-runtime/runtime/dynamic-agents.json` in the server folder. Save the file and Mineagen reads it again by itself: the agents' AI restarts and they go on. No server restart is needed.

| Setting | What it does |
|---|---|
| `limits.agentCap` | The most agents, from 1 to 16. Agents already in the world stay when you lower it. |
| `limits.goalQueueCap` | No effect. The game keeps up to 32 waiting tasks for each agent. |
| `limits.planningConcurrency` | How many agents may think at the same time. It is never more than `agentCap`. |
| `bridge.port`, `voice.port` | The two ports the game and its AI use to talk to each other on this computer (25570 and 8766). They are not open to the network. |
| `claude.models`, `claude.reasoningEfforts` | The Claude models and thinking levels people can pick. |

The file is strict: a misspelled name, a comment or a number in quotes is refused. Then no agent can think until it is corrected. (A file that is cut off or is no valid JSON is left alone while the agents play: they go on with the settings from before.) The server console says which entry is wrong, and so does `/mineagen start`.

**Two servers on one computer** need different ports. Give the second one its own `bridge.port` and `voice.port`.

## Who may do what

- Operators (permission level 2 or higher) can create, command and remove agents. There are no finer rights and no limits per operator.
- Everybody can write to an agent with `/msg` or `/mineagen dm`. Each message that wakes an agent uses your AI account. From players who are not operators, one agent takes at most 6 such messages a minute from each player and 12 a minute from all together; it reads the rest later.
- Everybody decides about their own microphone with `/mineagen voice-consent`.
- Do not make an agent an operator.
- [What an agent notices](../README.md#status-and-limits) goes to the company behind its model, public chat included. Please tell your players.

## What Minecraft's own server settings do to agents

- **`spawn-protection`** (16 by default): once the server has an operator, only operators can dig or build this close to the world's spawn point. Agents are not operators, so they cannot either, and an agent that respawns there is stuck with it. Set it to `0`, or send agents further out. Mineagen tells operators once when an agent joins inside that area.
- **`max-players`**: agents count as players. With 10 places and 4 agents, 6 people fit.
- **`pause-when-empty-seconds`**: a server with an agent on it is not empty, so it does not pause, and the agents go on using your AI account. Type `/mineagen stop <agent>` for each agent when you want quiet. With no agent and no player on, the server pauses as usual and the agents' link to the coordinator stays up, so whoever joins next, or an agent you make from the console, does not wait for it.
- **`/kick`** does not remove an agent. It comes back by itself. Use `/mineagen remove <agent>`.

## When the agents can't think

`/mineagen start` and the control center say why. More is in `logs/mineagen-coordinator-error.log` and the server's own log, `logs/latest.log`.

| What you read | What to do |
|---|---|
| Node.js was not found, or is too old | Install Node.js 22 or newer for the whole system, or give the path as in step 3 of the setup. |
| The settings file has a mistake | Correct the entry it names and save. |
| Another program or server has Mineagen's port | Give this server its own `bridge.port` and `voice.port`. |
| The AI stopped several times in a row | Look into the error log. It tries again every 10 minutes, or as soon as you change the settings file. |

Minecraft's `/reload` does not read Mineagen's settings and does not disturb the agents.

## Update

Stop the server, copy the world and `mineagen-runtime` somewhere safe, replace the Mineagen JARs, start again. The agents, their tasks and your settings stay.

Your settings file is never changed by an update, so new defaults, such as newer Claude models, do not reach you. To get them, stop the server, rename `dynamic-agents.json` and start: Mineagen writes a fresh one, and you copy your own changes over.

Tell your players which version you run now: everybody needs the same one. With another one they can still play, but if the two versions don't understand each other, the control center says so and stays empty.

If a new version's AI side fails three times at the start, Mineagen goes back to the one that worked before.

If a version can't read one of your saved agents, for example after you went back to an older Mineagen, the others stay. The console names the missing one, and the saved file is kept beside the new one as `codex_agents-unread-<date>.dat`, in `dimensions/minecraft/overworld/data/mineagen` in the world folder.

## Put a backup back

Stop the server and put back the world and `mineagen-runtime` from the same backup. With only the world put back, the agents still remember places and notes from the time that is now undone, until they see for themselves.

## Remove it

1. Type `/mineagen removeall`, read what goes, then type `/mineagen removeall confirm`. All agents leave at once, with everything they carry.
2. Stop the server. Mineagen then deletes its files and the agents' player files from the world folder, and says so in the console.
3. Delete the Mineagen JARs from `mods`. Carpet can go too if nothing else needs it.
4. Delete `mineagen-runtime`. It holds the agents' notes, the settings and any saved keys. The sign-in of Codex or Claude Code is not in there; use `codex logout` or `claude auth logout` for that.

The mod adds no blocks or items, so the world stays as it is, with everything the agents built.
