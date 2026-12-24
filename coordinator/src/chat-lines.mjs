import { getSwitch } from './switches.mjs';

/** chat.sideJobs: what takeTask may do to the task the agent is on. */
export const TASK_CHANGES = Object.freeze(['replace', 'after', 'stop']);
export const sideJobs = (environment = process.env) => getSwitch('chat.sideJobs', environment).value;

// Ordinary chat Minecraft judged meant for this agent (chat.hearsName); the server sends the mark only with that switch on.
const TO_YOU_LINE = 'Public lines marked toYou were probably said to you: answer with say audience:"public", or stay silent if they were not.';
const SIDE_JOB_LINE = 'An operator spoke while you work. Your goal stays: do what they ask now if it is small or urgent, then go back to the goal. "stop" or "wait here" first cancels the action they mean. takeTask only to change the goal itself: change:"replace" when they want this instead, "after" when it can wait until the goal is done, "stop" when they call the goal off.';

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
