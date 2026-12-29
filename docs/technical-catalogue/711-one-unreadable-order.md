# #711 Keep other bots online when one order is unreadable

- **Problem** A single damaged order could disconnect every bot each time Minecraft sent the saved orders. The first fix could confirm an order meant for another bot or forget that a bot was dead.
- **Solution** Each bot keeps its own place in the queue and its death and respawn details. The coordinator checks who the order belongs to and confirms it only after handling it or recognizing a replay.
- **Result** The first fix passed 0 of 17 additional checks for damaged messages, queues and respawns. The repaired version passed 17 of 17. These checks used simulated Minecraft messages.
