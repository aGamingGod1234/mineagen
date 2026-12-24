# Random places: slow the clock the moment an order ends (#682)

- **Problem:** at full speed, the game kept running while the test tool tidied up after an order, so every following order started from a slightly later world.
- **Solution:** the tool slows the clock the moment an order ends, then reads its numbers.
- **Result:** 84 extra game ticks after the middle order before, 6 after (measured, 47 places on one machine).
