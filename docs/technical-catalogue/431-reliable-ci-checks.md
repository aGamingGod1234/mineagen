# Pull request #431 — Verify test selection and remove duplicate CI work

## Telling a refused lava jump from a timeout

**Problem.** When the bot wanted a drop across a lava moat, a slow test machine could end the search before it examined the gap. The old check counted any missing route as a successful refusal. The control case could fail for the same reason.

**Solution.** Hold the clock still for this small route test and keep the search limit on explored positions. Require an explicit no-path result for a dangerous gap and a real route for a dry one. A separate test advances the clock to exercise the deadline.

**Result.** With the same eight preceding checks and artificial CPU contention, six of six runs failed before the change and all six passed after it. The revised test caught all three deliberately broken versions of the guard. These were local test runs. Gameplay was unchanged.

## Closing idle workers after the last test

**Problem.** The voice add-on finished its assertions and left a Minecraft worker waiting for more work. Gradle still had to wait for the process to exit.

**Solution.** Close the workers when the test program finishes, preserving a failed assertion even if shutdown also fails.

**Result.** In an isolated local 26.3 run, the wait from the last passing assertion to build completion fell from 60.4 seconds to 0.37 seconds. All 458 assertions ran. A deliberately broken assertion still failed. The savings in a full build depend on how much other work runs at the same time.
