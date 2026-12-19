# #449 Swim back through a low doorway for air

- **Problem** The bot tried to breathe under a solid roof. Its last remembered breath could be one block inside the flooded room, so following that memory left it underwater.
- **Solution** Remember the adjacent dry entrance too. When the bot returns to the flooded threshold and the doorway is still clear, it swims down and out. Under a sealed roof it can also swim sideways to find air.
- **Result** In ten paired practice runs at the low doorway, the bot drowned ten times with the escape disabled and surfaced unharmed ten times with it enabled. Across all 474 guard comparisons, both settings recorded 27 deaths. These tests do not establish a survival gain in full games.
