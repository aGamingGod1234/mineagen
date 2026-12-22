# #541 Practice rooms: leftover game servers no longer fill a machine's memory

- **Problem:** Test machines keep Minecraft servers warm to save start-up time. When each room needed different settings, the old servers piled up until the machine killed one in the middle of a room.
- **Solution:** Each side of a test shuts its own unused servers down when memory runs short, and a room that loses its server is thrown out instead of counting as a loss.
- **Result:** 6 plays lost their server in 63 rooms before, 0 in the first 55 rooms after (measured on practice machines; the 55 ran with a 3 GB limit, the final limit is 4 GB).
