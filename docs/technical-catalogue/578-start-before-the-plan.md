# The bot starts on its goal before the plan is written (#578)

- **Problem:** the bot stood still for most of a minute at the start of every game, because it waited for a long route plan although its goal was already known.
- **Solution:** the goal is sent to the game as soon as it is written, and the route plan joins the running game when it is ready.
- **Result:** first move after 11 s instead of 46 s (middle of 6 paired fresh worlds, measured), with no deaths in the first 10 minutes on either side. The stone pickaxe came sooner in 4 worlds, 6 s later in one, and in neither run of the sixth: too few to prove a difference.
