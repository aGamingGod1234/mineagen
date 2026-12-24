# #597 Hold the shield toward every shooter without stepping off a drop

- **Problem:** The bot could back away from one skeleton and expose itself to the other.
- **Solution:** Keep the shield pointed toward incoming fire while checking the next step for a drop.
- **Result:** In matched two-skeleton rooms without AI, played again on the final code, tries with an injury fell from 19 of 23 to 0 of 23 and deaths from 3 to 0. Falls in a separate ledge test fell from 19 of 20 to 0 of 20. Over every valid try, the extra ones included, injuries fell from 27 of 33 to 3 of 37 and deaths from 5 to 1. The rest is one known gap: the shield can go down when the second skeleton starts to draw about 0.35 seconds or more after the first arrow.
