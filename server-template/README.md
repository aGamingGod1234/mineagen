# Isolated Fabric server template

This tracked directory contains only the repository-owned template configuration. Generated Fabric libraries, Minecraft server files, mod JARs, worlds, logs, credentials, and EULA state are intentionally excluded from Git.

Materialize the runnable copy at `runtime/server-template` from the repository root:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\prepare-headless-server-template.ps1 -AcceptMinecraftEula
```

The command pins Minecraft 26.3, Fabric Loader 0.20.1, Fabric Installer 1.1.2, and Fabric API 0.165.0+26.3; verifies downloaded hashes; builds Mineagen; and installs the required Fabric Carpet JAR already tracked under `libs/`.

The Linux headless launcher copies this clean template for every scenario. After all owned processes stop, it removes the server and launcher JARs and the JARs in `libraries/`, `versions/` and `.fabric/` from the disposable copy. The quality runner does the same for its temporary template after the launcher closes. Worlds, mods, settings, logs, recordings and reports stay in place. The original template stays runnable.

Practice rooms normally link to one prepared server. If a room requires a full copy, its replay launcher also removes installation JARs after confirmed shutdown. It leaves pre-existing directories alone.

Set `ARENA_HEADLESS_KEEP_INSTALL=1` before launching to retain runnable copies for debugging. Calling the matrix launcher directly with `-KeepArtifacts` also retains its full installation.

The Reliability workflow also copies this template to a temporary directory,
replaces `mods` with the exact five JARs extracted from the Windows release ZIP,
waits for the server `Done` marker, runs `mineagen status`, and requires a clean
`stop`. This boot gate does not contact a model provider.

Passing `-AcceptMinecraftEula` confirms that the person running the command accepts the Minecraft EULA. Do not copy a world, launcher credentials, provider credentials, bridge secrets, RCON passwords, or generated server logs into this directory.

The offline gameplay listener is restricted to `127.0.0.1`. Do not remove or broaden `server-ip`.
