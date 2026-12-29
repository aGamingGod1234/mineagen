# #805 After an install or update the AI helper starts once, not twice

- **Problem:** After every install or update the mod mistook its own freshly unpacked files for somebody's edit, so it stopped the AI helper it had just started and started it again.
- **Solution:** The step that installs looks at the files once more before the launch, so it knows its own work from an edit and still reads any edit made meanwhile.
- **Result:** Helper starts after a real update 2 to 1 (5 of 5 runs each). A saved bot's first action after the server is up: 3.13 s to 1.69 s (measured, median of 5 runs a side, stand-in AI). No time gain on a slow disk.
