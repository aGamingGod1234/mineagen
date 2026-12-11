# #423 Eye search walks off a spot that hid its eye and throws once more, instead of refusing every later find (find.unseenHeading, off by default)

- **Problem:** an eye of ender thrown from a walled nook vanished from view at once, and the bot's eye search refused to do anything more about 360 times per room.
- **Solution:** after an eye whose flight was not seen, walk a few blocks off that spot before throwing one more, and stop after two unseen throws, so eyes are not burnt.
- **Result:** stuck 10 of 10 runs before, 0 of 10 after (measured, 20 live rooms, p = 0.00001); eyes spent 2 against 1 in 9 of 10 runs; a first version that rethrew in place spent 4.
