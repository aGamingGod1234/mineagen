/** The model's first cancel or replace of a blaze spawner hold is refused; the same call repeated within CONFIRM_MS goes through. */
export const CONFIRM_MS = 60_000;

/** An explicit bow or roof:false uses the ordinary fight. */
export function blazeHold(active) {
	const args = active?.arguments ?? {};
	return active?.actionType === 'fight_until' && /^(?:minecraft:)?blaze$/.test(args.mob)
		&& /^(?:minecraft:)?blaze_rod$/.test(args.untilItem) && args.roof !== false && !/^(?:minecraft:)?bow$/.test(args.weapon)
		&& (active.dimension == null || active.dimension === 'minecraft:the_nether');
}

/** Null when the model may cancel or replace the running action, else the refusal { code, message }. */
export function holdCancelRefusal(active, tool, refused, now) {
	if (!blazeHold(active)) return null;
	// Running from danger is never delayed: the gate also matches open-ground blaze fights the mod did not hold.
	if (tool?.kind === 'replace_action' && tool.actionType === 'flee_from') return null;
	if (refused?.actionId === active.actionId && now - refused.at <= CONFIRM_MS) return null;
	const verb = tool?.kind === 'replace_action' ? 'replaceAction' : 'cancelAction';
	return { code: 'CANCEL_CONFIRM_REQUIRED', message: `${active.actionId} is the blaze spawner hold: it fights from a roofed cell by the spawner and stops by itself at the rod count, a health or food floor, the time cap, or a gone or quiet spawner. Send the same ${verb} again within ${CONFIRM_MS / 1000} s to stop it anyway.` };
}
