# #395 Bot walls in when a blaze lights up, not after its first fireball

- **Problem:** A bot without a shield walled itself in against blazes only after the first fireball had cost it 7.5 to 11.5 health, because it watched for bows and crossbows and a blaze holds neither.
- **Solution:** It now reads the blaze's 3-second glow before each volley as the warning, the way a player does, and builds its walls during the charge-up.
- **Result:** Standing near blazes at full health, health lost fell from 114.5 to 0 over 16 fights. Walking past blazes at 10 health, deaths fell from 9 of 15 to 1 of 13. Both were measured in fight rooms, switch on against off on the same jar. The cost is that the bot stays boxed in instead of walking past.
