# Gameplay switches, one file each

To add a switch, add one file here. Nothing else lists switches: the coordinator (`../switches.mjs`) and the mod (`Switches.java`) both read these files.

`dig.layFloor.txt`, for a switch that is off until it has been tested:

```
side: server
default: off
status: experimental
why: What the bot does with it on, in a sentence or two, with the count that made it worth trying.
reader: DigLayFloor.java on (per dig)
retire by: 2027-01-31
retire test: The test and the result that keeps it, and what happens to the switch then.
```

- The file's name is the switch's name. Read it with `getSwitch('dig.layFloor')` or `Switches.get("dig.layFloor")`.
- On is `MINEAGEN_DIG_LAY_FLOOR=on`, or `-Dmineagen.dig.layFloor=true` for the server. `node scripts/list-switches.mjs` prints every switch with its variable, side and default.
- `side`: `coordinator`, `server` or `both`. A coordinator switch has no Java property.
- `status`: `default-on`, `default-off`, `experimental`, `diagnostic` or `deprecated`.
- `reader`: one line per place that reads it, with when it is read.
- `retire by` (a Singapore date) and `retire test` go together. After that date the tests fail until the switch is removed, made permanent or given a later date.
- To remove a switch, delete its file and the code that reads it. For a switch from before 25 Dec 2026, also delete its rows in `coordinator/test/switches.test.mjs`. Add a line to `scripts/quality/lib/retired-switches.mjs`, so that a test run that still asks for it is refused.

Older switches have extra lines: `env` or `property` (a different name, or `none`), and `reads` or `property reads` (how the typed value is read). New switches don't need them.

A line that cannot be read, or a switch the code names without a file, fails the build (`checkSwitchFiles`) and the tests. The coordinator and the server also refuse to start on one.

A branch from before these files: `git merge origin/main`, then `node scripts/move-switches-to-files.mjs`. It writes the branch's switches as files and names anything left to do by hand.
