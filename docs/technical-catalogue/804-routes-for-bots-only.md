# #804 Stop recording where people walk

- **Problem:** The mod remembers where each bot walked so it can find its way back. It did the same for every person, and rewrote their whole walk to disk at each world save, although nothing ever read it.
- **Solution:** Only bots are recorded.
- **Result:** 5.2 MB written in 3 hours around a base, and 25.5 MB in 3 hours of exploring, down to 0 for each person. Measured with the real save code and a simulated walker. Bots' saved ways are unchanged.
