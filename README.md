# Mineagen

Mineagen lets an AI model play Minecraft Java through a real player body, using Codex or Claude Code as its brain.

[ARCHITECTURE.md](ARCHITECTURE.md) draws out every system: the mod, the bridge, the coordinator, the model providers, the client UI and the test tooling.

## How it works

Each agent is a player on the server. It has collision, gravity, health, hunger and an inventory, and it plays in Survival, Creative or Adventure. The world runs at normal speed and nothing is slowed down for the agent.

The brain is an ordinary model that you already use through the Codex CLI or Claude Code. A local coordinator gives the model Minecraft tools: travel, mine, build, craft, smelt, fight, find things and obtain items. The mod carries out those actions in the game.

Models take seconds to answer, so a fast layer runs in the game in the meantime. Reflexes react to danger such as lava, fire, drowning, ledges, creepers and arrows without waiting for the model. Scripts the model writes keep the body working between model calls.

## What you need

- Minecraft Java Edition 26.1, 26.1.1, 26.1.2, 26.2, 26.3, 26.4 or 26.4.1.
- [Fabric Loader](https://fabricmc.net/use/installer/) 0.20.1 or newer (the Windows package needs exactly 0.20.1), [Fabric API](https://modrinth.com/mod/fabric-api) and [Fabric Carpet](https://github.com/gnembon/fabric-carpet/releases). The Windows package includes the last two.
- [Java 25](https://adoptium.net/temurin/releases/?version=25) and [Node.js](https://nodejs.org/) 22 or newer. The Windows package includes Node.js.
- [Codex](https://developers.openai.com/codex/cli) or [Claude Code](https://claude.com/claude-code), installed and signed in on the computer that runs the world. Mineagen uses that login. One of the two is enough.
- Cheats turned on in your world, or operator rights on a server. [How to turn on cheats](#turn-on-cheats).
- Optional, for voice: the Mineagen Voice add-on, Simple Voice Chat and an OpenAI API key.

## Quick start (Windows package)

Download the files from the [Releases page](https://github.com/aGamingGod1234/mineagen/releases). On Windows, take `mineagen-modpack-<version>.zip`. To [set it up by hand](#set-it-up-by-hand-linux-mac-or-without-the-package), take the mod JAR for your Minecraft version, such as `mineagen-<version>+mc26.3.jar`, and `mineagen-voice-<version>+mc26.3.jar` if you want voice. `SHA256SUMS.txt` lists the JAR checksums, and `mineagen-modpack-<version>.zip.sha256` the package checksum.

1. Install Minecraft 26.3 and start it once. Install Java 25; if its installer offers to set `JAVA_HOME`, say yes. Run the Fabric installer and pick Minecraft 26.3 and loader version **0.20.1**, also when it offers a newer one. Close Minecraft and its launcher.
2. Install Codex or Claude Code. Open PowerShell from the Start menu, type `codex login` or `claude auth login`, press Enter and sign in in your browser.
3. Extract `mineagen-modpack-<version>.zip` into a new folder. Right-click inside that folder, choose **Open in Terminal**, paste this line and press Enter:

   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\install-distribution.ps1
   ```

   It creates a separate `.minecraft-mineagen` game folder and a launcher profile named `Mineagen`.
4. Start Minecraft with that profile. Open a world [with cheats on](#turn-on-cheats).
5. Press `G` to open the control center and choose **New agent**. Or type `/mineagen summon`, which makes a Codex agent; for Claude Code, use `G`.
6. Give it a task: click the agent and type one, or type `/mineagen start <agent> Build a safe shelter before night`.
7. To talk to it, type `/msg <agent> <message>`. It hears ordinary chat too, but does not stop to answer it.

To build the package yourself, see [DEVELOPMENT.md](DEVELOPMENT.md).

### Turn on cheats

A new world: choose **Allow Cheats: ON** while you create it. A world you already have, from the pause menu (`Esc`):

- 26.3 and 26.4: **World Options**, then **Allow Cheats**.
- 26.2: **Options**, **World Options**, then **Allow Cheats**.
- 26.1: **Open to LAN**, **Allow Cheats: ON**, then **Start LAN World**. It lasts until you leave the world.

A hardcore world can't have cheats in 26.2, 26.3 and 26.4, so use another world there.

### Set it up by hand (Linux, Mac, or without the package)

1. Install Java 25, Fabric Loader 0.20.1 or newer for your Minecraft version, and Node.js 22 or newer.
2. Put these into the game's `mods` folder, each for your Minecraft version: Fabric API, Fabric Carpet and `mineagen-<version>+mc<minecraft>.jar`. For voice, add `mineagen-voice-<version>+mc<minecraft>.jar` and [Simple Voice Chat](https://modrinth.com/plugin/simple-voice-chat).
3. Usually there is nothing to do for Node.js: Mineagen finds it where the installer from nodejs.org or your Linux system puts it. A copy that your own account can change, such as one from Homebrew or nvm, is not used by itself, for safety. If the game says it can't find Node.js, show it the way. Type `which node` in a terminal (`where.exe node` on Windows) to see the path. In the Minecraft Launcher, open **Installations**, edit your Fabric installation, choose **More options** and add this to the end of **JVM arguments**, with your path: `-Dmineagen.nodePath=/usr/bin/node`. If the path has a space, as on Windows, copy the file instead: `node.exe` goes to `mineagen-runtime\runtime\toolchains\node\node.exe` in the game folder.
4. Install Codex or Claude Code, then sign in: type `codex login` or `claude auth login` in a terminal.
5. Start the game, open a world [with cheats on](#turn-on-cheats) and press `G`. The first time, the agents need a moment to wake up.

### One file for Prism Launcher or the Modrinth app

**Not available yet:** no release has this file. Use the Windows package above for now, or [build the file yourself](DEVELOPMENT.md#the-windows-release-zip) on Windows. It is `mineagen-<version>-windows.mrpack` and replaces steps 1 and 3 above.

1. Install [Prism Launcher](https://prismlauncher.org/) or the [Modrinth app](https://modrinth.com/app) and sign in to Minecraft there.
2. Import the file as a new instance. The launcher downloads Minecraft, Java and Fabric; the file holds the mods and Node.js. The launcher warns about mods that are not hosted on Modrinth. If you trust where you got the file, accept the warning.
3. Set the instance's memory to at least 4 GB (4096 MB), then start it.

To update, close the game and replace the two JARs in the instance's `mods` folder whose names start with `mineagen` with the same two of the newer version. Your worlds and agents stay. Importing a newer file makes a second instance without them.

## Commands

`<agent>` is the agent's name or short id. Press Tab to complete it. Most commands need operator permission.

### Create and manage agents

| Command | What it does |
|---|---|
| `/mineagen summon` | Create a Codex agent with the default model. |
| `/mineagen summon <model> <thinking> [name]` | Create a Codex agent with a chosen model and thinking level. |
| `/mineagen summon claude <model> <thinking> [name]` | Create a Claude Code agent. |
| `/mineagen summon-configured <provider> <model> <thinking> <speed> <game_mode> <name>` | Create an agent with every setting given. |
| `/mineagen list` | List your agents and what each one is doing. |
| `/mineagen status [agent]` | Show the state, current task and queue. |
| `/mineagen respawn <agent>` | Respawn a dead agent. |
| `/mineagen remove <agent>` | Delete an agent and its saved state. |
| `/mineagen removeall` | Delete every agent and what Mineagen keeps in the world, for good. It asks first. |

### Give tasks

| Command | What it does |
|---|---|
| `/mineagen start <agent> <task>` | Start a task now. A new agent waits until you do this. |
| `/mineagen queue <agent> <task>` | Add a task to run after the current one. |
| `/mineagen steer <agent> <instruction>` | Change the current task while it runs. |
| `/mineagen stop <agent>` | Pause the agent. |
| `/mineagen resume <agent>` | Continue after a pause. |
| `/mineagen goal complete <agent>` | Confirm a task that waits for your sign-off. |

### Talk and watch

| Command | What it does |
|---|---|
| `/mineagen dm <agent> <message>` | Message an agent privately. Vanilla `/msg`, `/tell` and `/w` to an agent reach it too. |
| `/mineagen auto <agent>` | Turn the agent's progress messages in chat on or off. |
| `/mineagen audit <agent>` | Show the outside interventions recorded during the current task. |
| `/mineagen spectate <agent>` | See through the agent's eyes. `/mineagen spectate exit` returns you. |
| `/mineagen takeover <agent>` | Control the agent's body yourself. `/mineagen takeover exit` hands it back. |

### Voice

| Command | What it does |
|---|---|
| `/mineagen voice-consent on`, `off` or `status` | Allow the agents to hear your microphone, or stop it. It is off until you turn it on, for operators and the host too, and your choice is kept on that world. The reply names the service that receives your voice; if the server later uses another one, your microphone is off again until you choose. |
| `/mineagen voice profiles` | List the available voices. |
| `/mineagen voice profile <agent> <voice> [tone] [speed] [radius]` | Save an agent's voice. |
| `/mineagen voice say <agent> <text>` | Make an agent say a line in its voice. |

## Features

- **Control center.** Press `G` to create agents, pick provider, model, thinking level, speed and game mode, give tasks, pause, resume, respawn or remove them. It also shows which model CLIs it found on the machine and whether they are signed in.
- **Codex and Claude Code.** Each agent can use a different provider and model. Codex models come from your installed CLI; Claude models come from the coordinator's configured list.
- **Spectate and takeover.** `/mineagen spectate` shows the agent's own first-person view with its hand, hotbar, health and open screens. `/mineagen takeover` pauses the model and gives you its body. When you leave, the model gets a short report of what you did.
- **Live windows.** From the control center you can open a plan window with the agent's task map and a model terminal with its output and tool calls.
- **Voice.** With Mineagen Voice and Simple Voice Chat, agents speak their replies out loud near their body and can hear players who turn on consent. Speech uses OpenAI text-to-speech and transcription with your own OpenAI API key.
- **Skins.** Codex agents wear an OpenAI skin and Claude agents a Claude skin, so you can tell them apart.
- **Several Minecraft versions.** One source tree builds for 26.1.x, 26.2, 26.3 and 26.4.x.

## Status and limits

- Mineagen is early (0.3 test builds) and changes often.
- Worlds and installs made with builds named Arena Agents are not carried over. Agents saved in those worlds are not loaded. Install the package from a fresh folder.
- Camera blocks and the Tripod Camera have been removed. Worlds that contain them lose them when they load.
- No agent has beaten the Ender Dragon from a fresh spawn yet. That is the end-to-end test the project works toward. [The goal page](docs/goal-progress.md) has the latest results, and [the architecture notes](docs/architecture.md) show where runs get stuck.
- Learning from past games is a goal. Agents keep facts, chat and task memory, but it has not been shown to make them better from one game to the next.
- Agents run on your own Codex or Claude account, so their model calls use that account's usage.
- Only Windows has a packaged installer. On other systems, [set it up by hand](#set-it-up-by-hand-linux-mac-or-without-the-package). For a dedicated server, follow [Running a server](docs/server-owners.md).
- **What leaves your computer.** What an agent notices is sent to the company behind its model, OpenAI (Codex agents) or Anthropic (Claude agents), under your account. That includes the public chat of everyone on the server, messages to the agent, players' names and Minecraft account ids, where the players it can see stand and what they hold and wear, the player list with connection bars and scores, join, death and other server messages, what is in the chests it opens, and the signs and books it reads.
- **What does not.** Private messages between two players, what other players carry in their bags, their IP addresses, and screenshots are not sent. Mineagen sends nothing to its makers. Do not make an agent an operator: it would then also see the server's command messages.
- **Voice.** A microphone is heard only if its own player turned it on. That sound goes to the speech service, OpenAI unless you set another one, also for Claude agents. So does the text that agents speak aloud.
- **Tell your players.** The other players are not asked, so if you run a server, please tell them.
- Agents use your CLI login by default. You can instead save an API key per provider in the control center. A saved key works only in a world you host yourself. On Windows it is normally encrypted to your Windows account; elsewhere it is a file only your account can read.
- Your login and keys are used only with that provider, unless you switch **Runs on** to boat. Then your Codex and Claude sign-ins and saved keys are also copied to your boat.dev machine for that session, and everything your agents notice passes through it.
- Spectate and takeover need the Mineagen client mod.

## More

- [Running a server](docs/server-owners.md): setup without the installer, settings, rights, limits, updates and removal.
- [DEVELOPMENT.md](DEVELOPMENT.md): building, Minecraft targets, tests, the Windows package and detailed behaviour.
- [ARCHITECTURE.md](ARCHITECTURE.md): a map of every system and how they connect.
- [docs/architecture.md](docs/architecture.md): the body loop in detail, and where full-game runs get stuck.
- [CONTRIBUTING.md](CONTRIBUTING.md): how to build, test and open a pull request.
- Source: https://github.com/aGamingGod1234/mineagen

## Licence

Mineagen is released under the [MIT License](LICENSE). Third-party material keeps its own terms. Minecraft is a trademark of Mojang. Claude, Codex and their logos belong to their owners, and the MIT License grants no rights to those names or marks. Mods fetched by `scripts/fetch-libs.sh`, including Simple Voice Chat, are not part of this repository and carry their own licences.
