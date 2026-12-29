# #812 A bot removed while its order is being read no longer cuts off the others

- **Problem:** Removing one bot could cut every other bot off from its AI. Minecraft was still answering a question about the removed bot, and the AI side treated an answer about a bot it no longer had as a sign that the whole connection was broken.
- **Solution:** The AI side remembers which bots were removed on the current connection, and drops late answers about them. An answer about a bot it never had still ends the connection.
- **Result (measured, real server with a made-up AI):** removing a bot at the worst moment on a slow link cut off the others 39 times in 45 before and 0 in 45 after. Each cut lasted about a second. At random moments it is rare: the late answer came for 2 of 1,008 removed bots on a normal link and 8 of 648 on a slow one.
