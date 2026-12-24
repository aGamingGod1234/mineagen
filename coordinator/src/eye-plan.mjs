import { getSwitch } from './switches.mjs';

// A portal takes 12 eyes less its filled frames; each throw breaks 1 in 5, so the Nether gathers to a margin. Back in the Overworld only the frame minimum sends the body back for more.
export const FRAME_EYES = 12;
export const EYE_PLAN = 15;
/** The eyes the Nether is gathered for: 14 with fight.blazeSurvival. */
export const eyeTarget = (environment = process.env) => getSwitch('fight.blazeSurvival', environment).value ? 14 : EYE_PLAN;
// 2 blaze powder per rod: 8 rods make 16 powder, one spare over the 15 eyes.
export const ROD_PLAN = Math.ceil(EYE_PLAN / 2) + (EYE_PLAN % 2 === 0 ? 1 : 0);
export const PEARL_PLAN = EYE_PLAN;
