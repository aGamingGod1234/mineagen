# #580 Protect the blaze shelter while digging and keep automatic return off by default

- **Problem** The bot mistook its own shelter for a trap. It could dig through its roof or wall, or keep mining after a block was gone.
- **Solution** Release attack as soon as the block disappears. Remember finished shelters with a turning entrance and avoid digging through them while another way out is available.
- **Result** Across ten selected views of one scene with an open exit, the bot mined its shelter 8 times before and 0 after. With cobblestone blocking the exit, it mined its shelter 10 times before and 0 after. These scripted tests measured block damage. The order still often failed.

- **Problem** When a blaze interrupted a swing, the bot could abandon a usable shelter.
- **Solution** An optional return to the same shelter clears obstructions and retries interrupted mining up to four times in total while checking danger.
- **Result** In four matched volleys across two worlds, returns rose from 1 to 4 and average damage rose from 8.7 to 15.3 health points. These small scripted trials leave safety uncertain, so automatic return stays off.
