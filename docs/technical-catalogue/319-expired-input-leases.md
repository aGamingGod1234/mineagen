# PR #319 Keep fights and movement running after input leases expire

- **Problem** A fight could stop with an exception when it resumed after another action had held the controls long enough for the fight's input lease to expire.
- **Solution** When a running action has fresh input ready, it replaces its expired lease at the original priority. The expired keys still release on schedule.
- **Result** The deterministic regression produced one exception before the fix and zero after it. In a headless Minecraft server, the player resumed a walk after eating and reached its destination.
