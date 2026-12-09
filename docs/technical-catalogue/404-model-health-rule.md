# #404 Batches mark games played on a slow or failing model as invalid

- **Problem:** Games played while the AI model was overloaded were scored as if the bot had played badly, so a slow account could make good code look worse. On 6 Dec, half of 24 games ran on a sign-in where up to 55% of model turns timed out.
- **Solution:** Every game now gets a model health check from its own records (answer times and failed turns, in 10-minute windows), and games on a sick model are set aside instead of scored.
- **Result:** On 52 past games the check flagged 23 of 23 slow-model games and 0 of 29 healthy ones. The rule was fit on 24 games and tested once on 28 it had never seen (measured by running the scorer on saved records against hand-sorted labels).
