# #402 Lit-portal switch: cross with the food carried

- **Problem:** after lighting its Nether portal, the bot walked away to collect a food quota before crossing. In the 6 Dec games 14 of 14 first portals were left within 18 minutes, most of them by bots already in full iron with a shield.
- **Solution:** a switch (`portal.door`, default off) that lets an armoured bot at its lit portal cross with the food it carries, with at most one short cook or hunt, plus a second switch (`prep.rulesOff`) that turns all the pre-crossing stock rules off together so a full-game A/B can compare the two.
- **Result:** in replayed decisions at a lit portal, the bot chose to cross 12 of 28 times with the switch vs 2 of 30 without (measured, decision replay, Fisher p = 0.0018); bots still missing armour kept finishing it first (crossed 2 of 26 vs 5 of 25). Full-game effect not measured yet.
