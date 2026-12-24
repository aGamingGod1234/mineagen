// "Follow me" and "bring me that": two do_step verbs that name a player. Offered only with players.followGive on; the
// body walks to the player (ServerFollowController.java), stays beside them, and for give throws them the items.
import { getSwitch } from './switches.mjs';

export const PLAYER_VERBS = Object.freeze({ follow: 'follow_entity', give: 'give_item' });
export const PLAYER_ACTIONS = Object.freeze(Object.values(PLAYER_VERBS));
/** Appended to do_step's description of target. */
export const PLAYER_TARGET_HELP = ' follow {player,distance?,timeoutMs?} stays beside a player until cancelled; give {player,item,count?} walks to them and throws it to them (no count: all held).';

const DEFAULT_DISTANCE = 3;
const FOLLOW_MS = 600_000;
const GIVE_MS = 300_000;

export const playerVerbs = () => getSwitch('players.followGive').value ? PLAYER_VERBS : {};
export const isPlayerVerb = (verb) => Object.hasOwn(playerVerbs(), verb);

/** The action arguments of a follow or give target; `invalid` throws the caller's own error. */
export function playerOrder(verb, target, invalid) {
	const gives = verb === 'give';
	const { player, item, distance = DEFAULT_DISTANCE, count, timeoutMs = gives ? GIVE_MS : FOLLOW_MS, ...extra } = target;
	const keys = gives ? 'player, item, count, timeoutMs' : 'player, distance, timeoutMs';
	const wrong = [...Object.keys(extra), ...(gives ? (target.distance === undefined ? [] : ['distance']) : ['item', 'count'].filter(key => target[key] !== undefined))];
	if (wrong.length > 0) invalid(`${verb} takes ${keys}; not ${wrong.join(', ')}`);
	if (typeof player !== 'string' || player.trim().length === 0) invalid(`${verb} needs player: the name or uuid of the one who asked`);
	if (!gives) return { targetSelector: player.trim(), distance, timeoutMs };
	if (typeof item !== 'string' || item.trim().length === 0) invalid('give needs item: the id of what you hold');
	const id = item.trim().toLowerCase().replaceAll(' ', '_');
	return { targetSelector: player.trim(), itemId: id.includes(':') ? id : `minecraft:${id}`, ...(count === undefined ? {} : { count }), timeoutMs };
}
