# #517 Judges: a Codex judge goes through the relay or is refused before anything spends

- **Problem:** The program that grades the bot's answers ignored the account relay and billed the provider directly. On the current Codex CLI it also could not start at all.
- **Solution:** The grader now carries the relay setting on its command line, with secrets kept in its environment. With no relay, it stops before any game or model call spends.
- **Result:** Measured with the real CLI against a local stand-in relay: 12 of 12 concurrent grading calls went through the relay, where 0 of 12 could launch before. With no relay, the check stops the run before anything spends, and 0 grading calls are made.
