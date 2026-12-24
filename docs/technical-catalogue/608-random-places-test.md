# #608 Tell in about an hour whether a build finishes more of the jobs it starts

- **Problem:** A change to the bot could look good in a practice room built for it and do nothing in a real game, and full games take a night and differ too much from each other to show a small gain.
- **Solution:** Take real orders from recorded games, turn and move them to random spots in brand-new worlds with the same bag, health and time of day, and let the old and the new bot play the same spots at three times normal speed.
- **Result:** The same bot scored 57.9% and 58.1%, and a slightly weakened one 46.9% (measured, 403 places a side). At 3x speed 134 of 189 places were finished, against 133 at normal speed (measured).
- **Problem:** The test hid deaths. When the bot was killed in the pause between two jobs, the next job failed with an odd error, and the test threw the place away as broken instead of writing down a death.
- **Solution:** After any failure the test first asks the server whether the bot has died, and counts the place with its death. Older results are read again the same way.
- **Result:** The servers' own logs held 49 deaths where the test had counted 27 (measured, over one trial, three first looks and one judged round).
