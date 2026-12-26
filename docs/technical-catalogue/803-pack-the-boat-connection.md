# #803 Pack the messages between a player's computer and their Boat machine

- **Problem:** A bot running on a rented machine needs a constant description of the world from the player's home. It was sent as plain text, though nearly all of it repeats the last look, so eight bots used about 2.4 GB of upload an hour. Simply packing the stream lost the last message every time a connection closed, because the connection shut before the packing finished.
- **Solution:** Both ends remember the last 1 MB of the conversation, enough for eight bots' looks, and send only what is new, at once. On a close, each end finishes packing and unpacking first.
- **Result (measured on one computer with recorded game traffic, three runs each way):** upload fell from 336 to 13 MB an hour for one bot, and from 2,370 to about 62 for eight. The median delay rose by about 1.5 ms. The last message arrived 40 of 40 times each way, against 0 of 40 with the simple version. Not yet tried on a real rented machine.
