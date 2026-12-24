# Mineagen Windows package

<!-- Packaging fills in the @...@ versions from the build (gradle.properties or gradle/mc/<target>.properties). -->

This ZIP contains the Mineagen mod pack, its local coordinator, and a pinned
Node.js runtime. It does not contain a Minecraft account, Java, the Minecraft
launcher, provider logins, worlds, logs, or credentials.

## Before installation

- Install the official Minecraft Launcher and start Minecraft @MINECRAFT_VERSION@ once.
- Install Java 25 and set `JAVA_HOME` to its folder, or add `-JavaPath "<path to javaw.exe>"` to the command below. If `JAVA_HOME` still names an older Java, the installer uses that one and stops.
- Install Fabric Loader @LOADER_VERSION@ for Minecraft @MINECRAFT_VERSION@ in the normal launcher directory. Pick exactly that version, also when the Fabric installer offers a newer one.
- Close Minecraft and the launcher.
- Install Codex or Claude Code, then sign in: type `codex login` or `claude auth login` in PowerShell. Provider credentials stay outside this package.

## Install or update

Extract the complete ZIP to a local directory. Right-click inside it, choose **Open in Terminal**, and run:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\install-distribution.ps1
```

The installer creates the separate `%APPDATA%\.minecraft-mineagen` game
directory and the `Mineagen` launcher profile. It preserves unrelated mods,
replaces the package-owned mod JARs, removes older `mineagen-*.jar` files,
and installs the matching coordinator and Node.js runtime. It generates local
bridge and voice secrets in the installed runtime directory.

## Your first agent

1. Start Minecraft with the `Mineagen` profile.
2. Open a world with cheats on. For a world you already have: `Esc`, **World Options**, **Allow Cheats**.
3. Press `G`, choose **New agent**, then give it a task.

## What an update does

An update stages and verifies files before it changes the active installation.
If an update fails, the installer restores the previous package-owned JARs,
coordinator runtime, Node.js runtime, and launcher profile. It keeps one
last-known-good coordinator and Node.js backup.
Run the same command again after an interrupted update. The runtime installer
recovers its recorded transaction before it starts the new update.

The ZIP includes Mineagen, Mineagen Voice, Fabric API, Fabric Carpet, and Simple Voice Chat.
