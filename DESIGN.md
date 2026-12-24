# Design system: Mineagen control center ("Campfire map")

This is the visual direction. `ConsoleTheme.java` (colors), `ConsoleDraw.java` (frame, wells, bevels), `PixelMark.java`
(signs) and the widgets under `src/client/java/dev/agaminggod/mineagen/client/gui/` define the rendered values.

## Idea

The control center should look like a screen Minecraft could have shipped: the game's own font, one-pixel bevels, item
and hotbar pictures from the player's own resource pack, on a dark warm panel. It opens over a live world, usually at
GUI scale 3 on a 1080p screen, which is a 640x360 canvas.

## Colors

| Name | Value | Used for |
| --- | --- | --- |
| Panel, raised, well | `#26252B`, `#3A3941`, `#17161A` | the frame, what stands out, what is sunk in |
| Light edge, dark edge | `#55535E`, `#0E0D10` | the bevel |
| Chalk, ash | `#F4F1EA`, `#B4B0B8` | text and quieter text; there is no third grey for text |
| Emerald | `#5FE08C` | working, ready, done, the current choice |
| Amethyst | `#CDA8FF` | thinking |
| Lantern | `#FFC95E` | where the bot is now, and a warning |
| Redstone | `#FF7A6B` | needs you, died, danger |
| Water | `#7FC4FF` | where the bot runs |
| Play green | `#2F7D3C` with white text | the one main action of a page |

Codex green and Claude orange belong to those tools' own marks and nothing else.

## Type

Minecraft's font with its shadow, at 1x and 2x only. Any size between breaks its pixels.

Write in the player's words ("Ready. Give it something to do."). Never show account names, protocol slugs or raw limit
kinds.

## Shape

- One frame per page. No boxes in boxes: group by space, a line, or a sunken well.
- Bevels are one pixel: light on top and left of what stands out, swapped for what is sunk in. No rounded corners, no
  gradients, no glow.
- A 4 px grid. Slots are 18, buttons on the first page 20 (24 elsewhere), heads 16.
- Signs are drawn pixel by pixel in `PixelMark`. Every bot state has a shape of its own, so none is told by color alone.

## The first page

From the top: a tab per bot standing on the frame (names for up to five bots, faces from six on, the chosen one always
named), "Runs on this PC" beside them, the window on the bot, its name and state with hearts, food and hotbar, one button
for what the bot can do next (Stop, Resume or Respawn), and `...` for everything needed less often. Below are the plan on the
left and what the bot did on the right, then the task box with Later and Send.

When there is less room the window gets lower first, then the hotbar goes, then plan and activity cut their last rows.

## Motion

Motion answers input: hover eases over about 120 ms. Nothing loops for decoration, and a rebuilt widget starts settled.

## Keyboard

Every action can be reached with Tab and pressed with Enter. The focused control has a chalk ring. Escape closes the
innermost thing first: a list, the `...` menu, the drawer, then the screen.
