import { getSwitch } from './switches.mjs';

/** chat.sideJobs: what takeTask may do about the task the agent is on. "first" leaves the goal alone and never reaches Minecraft. */
export const TASK_CHANGES = Object.freeze(['first', 'after', 'correct', 'instead', 'stop']);
export const sideJobs = (environment = process.env) => getSwitch('chat.sideJobs', environment).value;

// Ordinary chat Minecraft judged meant for this agent (chat.hearsName); the server sends the mark only with that switch on.
const TO_YOU_LINE = 'Public lines marked toYou were probably said to you: answer with say audience:"public", or stay silent if they were not.';
const SIDE_JOB_LINE = 'An operator spoke while you work. For a request, takeTask with change: "first" do it now and your goal goes on after (any favour or errand), "after" it can wait until the goal is done, "correct" they change a detail of the goal (which, how many, where): it goes on with their words added, "instead" only if they drop the goal for something else, "stop" if they tell you to stop or call it off; it can be resumed. "wait" or a warning about this moment: cancel that action, the goal stays. Questions need no takeTask.';

const operatorSpoke = (entry) => entry?.operator === true && (entry.scope === 'direct' || entry.kind === 'proximity_speech' || entry.toYou === true);

/** The sentence about the unread messages in this wake, or null. `busy` is an agent with a running task. */
export function chatLine(entries, { busy = false, environment = process.env } = {}) {
	const lines = [];
	if (busy && entries.some(operatorSpoke) && sideJobs(environment)) lines.push(SIDE_JOB_LINE);
	if (entries.some((entry) => entry?.toYou === true)) lines.push(TO_YOU_LINE);
	return lines.length === 0 ? null : lines.join(' ');
}

/** True for a message a task may come from: a whisper, speech nearby, or ordinary chat meant for this agent. */
export const givesTask = (entry) => (entry?.kind === 'player_message' && (entry.scope === 'direct' || entry.toYou === true))
	|| (entry?.kind === 'proximity_speech' && entry.scope === 'proximity');
