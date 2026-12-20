import { getSwitch } from './switches.mjs';

// After a step starts, the model is told to end its turn, and in Codex code mode that costs one more model call whose
// only output is the turn end. Interrupting the turn right after the started step's result is sent saves that call.
// The model's next turn then sees the exec call as aborted instead of the RUNNING result, so it is off until paired
// games show play holds; a 20-point decision test found 0 of 20 re-issued steps in either form.
export const endTurnAtStepStart = (environment = process.env) => getSwitch('codex.endTurnAtStepStart', environment).value;

// Only a plain started-step result ends the turn early. A steer riding on the result needs the model's reply, a queued
// steer waits for this turn's end, and another tool still running in the turn would lose its result.
export function shouldEndTurnAtStepStart({ result, steered, otherToolsUnfinished, steerQueued }) {
	return result?.step?.started === true && steered === null && otherToolsUnfinished === 0 && steerQueued !== true;
}
