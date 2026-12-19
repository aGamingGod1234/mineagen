# #440 Rooms report what they did to the bot before play start

- **Problem:** A test room for lava pools put the bot in the lava before its clock started: once by mistake while it was meant to be standing on the rim, then again on purpose. Results that looked like the bot walking back into the pool were the room's own fault.
- **Solution:** Every room now reports any damage taken and any distance moved before its clock starts, and flags it in the batch summary. The broken room stands the bot on dry ground.
- **Result:** Measured in practice rooms. Pool-3 runs dipped before the clock fell from 48 of 50 to 0 of 20. Pool-3 deaths on main fell from 3 in 20 to 0 in 20 once the room was fair. The flag caught a second fault on its first batch: the escape started before the clock in 13 of 20 runs.
