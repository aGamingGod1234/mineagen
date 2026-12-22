# #529 Ship the file the AI helper needs to start

- **Problem:** The mod's AI helper worked in every test and could not start in the mod players install. One new line had pulled in a file that the build leaves out.
- **Solution:** Ship the file, and check on every change that every code file the helper imports is also in the box.
- **Result:** Helper start from a built mod: 0 of 1 before, 1 of 1 after (measured, with the missing file put into the built mod by hand). The new check found this one missing file and no others.
