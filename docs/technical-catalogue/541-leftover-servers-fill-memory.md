# #541 Practice rooms: leftover game servers no longer fill a machine's memory

- **Problem:** Test machines keep Minecraft servers warm to save start-up time. When each room needed different settings, the old servers piled up until the machine killed one in the middle of a room.
- **Solution:** Each side of a test shuts its own unused servers down when memory runs short, and a room that loses its server is thrown out instead of counting as a loss.
- **Result:** The machine killed at least 10 servers in 63 rooms before and 2 in 79 rooms after (counted from the system logs of three practice machines, with a 3 GB limit; the final limit is 4 GB). The two left were on machines too small for the servers in play.
