# One small file per gameplay switch (#699)

- **Problem:** many agents add gameplay switches at the same time, and every one of them had to edit the same three lists. Of 146 merges that clashed in the last 21 days, 56 clashed in the switch lists or the list of Java checks, and in 32 of those nothing else clashed (counted by replaying every merge once).
- **Solution:** one file per switch. The build joins them into the jar, and stops on one that is missing or cannot be read.
- **Result:** three shared lists to edit before, none now. How many clashes this saves is not measured yet.
