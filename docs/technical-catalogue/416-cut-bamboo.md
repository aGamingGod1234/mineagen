# #416 A walk stuck in bamboo cuts the stalks in its way

- **Problem:** a bot boxed in by a bamboo jungle stood still. Its "tunnel through" step aimed at the middle of each block, but a bamboo stalk stands off-centre, so the bot swung at empty air and never broke anything.
- **Solution:** after a stall with bamboo in the way, the bot aims at the stalk itself and cuts each one at its base, then walks on.
- **Result:** in a bamboo crossing room (measured, 10 runs per side), the bot got out 1 of 10 times before and 10 of 10 after, reaching 91 to 240 blocks. It died 0 times either way.
