# Wait together and calmly while the AI provider refuses (#777)

- **Problem:** When the AI service was overloaded, our bots made it worse. Each one asked 30 times in 24 seconds, gave up, and started over, and none knew that the others were being refused too.
- **Solution:** All bots on a server share one growing wait with a random part, and one of them knocks for everyone. The bot's body carries on with what it was doing.
- **Result:** Ten bots through a 20-minute refusal: about 13,500 refused calls before, about 135 now. Measured with a stand-in service and a simulated clock; the calls per turn were measured with the real Codex program. The price: after such a long refusal the bots come back about half a minute later (41 seconds after it ends, 14 before).
