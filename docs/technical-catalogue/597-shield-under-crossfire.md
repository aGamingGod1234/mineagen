# #597 Hold the shield toward every shooter without stepping off a drop

- **Problem:** The bot could back away from one skeleton and expose itself to the other.
- **Solution:** Keep the shield pointed toward incoming fire while checking the next step for a drop.
- **Result:** In matched two-skeleton rooms, runs with an injury fell from 18 of 23 to 0 of 23 and deaths from 4 to 0. Falls in a separate ledge test fell from 19 of 20 to 0 of 20. Measured during development of #582.
