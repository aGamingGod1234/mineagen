# Keeping a bot on its current job after a refusal (#781)

- **Problem** A new order the bot could not accept could interrupt its current job or come back after a reconnect.
- **Solution** Match each refusal to the request that caused it. The server removes just that request. If a reply goes missing, the coordinator can repeat the warning without translating the order again.
- **Result** Replay of a rejected order fell from two of two simulated reconnects to zero of two. Seven staged server cases passed using scripted answers, including a busy bot continuing its current task.
