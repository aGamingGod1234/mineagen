# Seeing the Nether past the edge of the preview (#732)

- **Problem** A missing stretch of terrain could let the preview reveal ore behind a wall. Buried lava could appear even when the bot could not see it.
- **Solution** Check the view from the bot’s eyes, stop at unknown ground and use the same visible faces to decide which solid blocks and fluids the preview can draw.
- **Result** In four offline views of a constructed ledge, exposed ore remained visible in all four. Hidden ore beyond an unloaded gap and buried lava each went from visible in four views to none. These checks inspected the data supplied to the renderer.
