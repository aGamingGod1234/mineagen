# #671 One finished order the AI side cannot read no longer cuts the bot off for ever

- **Problem:** One finished order with an unreadable detail was sent again after every reconnect and refused every time, so the bot stood still for ever.
- **Solution:** The AI side keeps the outcome it can prove, drops only the unreadable detail and confirms the order.
- **Result:** Bots that never acted again went from 82 to 0 in the same 300 broken connections (measured with invented faults, not in games).
