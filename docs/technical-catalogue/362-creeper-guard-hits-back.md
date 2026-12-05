# #362 Cornered by a lit creeper, raise a hotbar shield or hit it back

- **Problem:** A bot cornered by a creeper with a shield in its hotbar, or with no shield, did nothing and took the full blast. Its guard threw an error every tick, and once that was fixed its sword swing was sent as a held attack button, which only lands a hit on the moment the button goes down, so the creeper was never hit.
- **Solution:** The guard now takes the hotbar shield into its hand and raises it, and with no shield lands a real attack on the creeper in its crosshair once the sword has recharged, the same way the bot's other fights hit.
- **Result:** Dead-end tunnel room (measured): with a hotbar shield, died 10 of 10 before, 0 of 15 after; with no shield, died 20 of 20 with the error fixed alone, 0 of 10 with the real hit (1 hit landed per run, blast damage 24 to 11-14).
