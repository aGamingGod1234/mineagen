// A fake body checks every move the way the production body does (coordinator/src/native-tool-runtime.mjs), so a move
// the game refuses fails its unit test instead of failing in a game. The wrap only checks: the fake still gets the raw arguments.
// Tests import searchFor, runObtain, keepKit, lootChest, followEyes, findPortalRoom, pickUpThrownEye, runErrand, runEnchant, runBrew and runAnvil from here, not from src.
import { after } from 'node:test';
import { normalizeMinecraftToolCall } from '../../src/native-minecraft-tools.mjs';
import { validateAction } from '../../src/schema.mjs';
import { searchFor as searchForUnchecked } from '../../src/find-search.mjs';
import { runObtain as runObtainUnchecked } from '../../src/obtain-runner.mjs';
import { keepKit as keepKitUnchecked } from '../../src/kit-habit.mjs';
import { lootChest as lootChestUnchecked } from '../../src/loot-step.mjs';
import { runEnchant as runEnchantUnchecked } from '../../src/enchant-run.mjs';
import { runBrew as runBrewUnchecked } from '../../src/brew-run.mjs';
import { runAnvil as runAnvilUnchecked } from '../../src/anvil-run.mjs';
import { followEyes as followEyesUnchecked } from '../../src/find-eyes.mjs';
import { findPortalRoom as findPortalRoomUnchecked } from '../../src/find-portal-room.mjs';
import { pickUpThrownEye as pickUpThrownEyeUnchecked } from '../../src/eye-pickup.mjs';
import { runErrand as runErrandUnchecked } from '../../src/portal-bag.mjs';

export const CHECKED_BODY = Symbol.for('mineagen.test.checkedBody');
const refusals = [];

after(() => {
	const unexpected = refusals.filter((row) => !row.allowed);
	if (unexpected.length > 0) {
		throw new Error(`${unexpected.length} fake-body move(s) the real tool refuses:\n${unexpected.map((row) => `  ${row.call}: ${row.message}`).join('\n')}`);
	}
});

function check(name, args, call, allowed) {
	try {
		// The search body sends escape without the act tool; the bridge checks it against the action schema on the way out.
		if (name === 'escape') return validateAction({ type: 'escape', timeoutMs: 60_000, ...args });
		const normalized = normalizeMinecraftToolCall(name, args);
		if (name === 'act' && normalized.kind !== 'action') throw new Error(`expected one body action, got ${normalized.kind}`);
		return normalized;
	} catch (error) {
		refusals.push({ call, message: String(error?.message ?? error), allowed });
		const refused = new Error(`fake body: the real tool refuses ${call}: ${error?.message ?? error}`);
		refused.code = error?.code ?? 'INVALID_MINECRAFT_TOOL_ARGUMENTS';
		throw refused;
	}
}

const describe = (name, args) => { try { return `${name} ${JSON.stringify(args)}`; } catch { return name; } };

/** Checks one act as the search body does: escape against the action schema, every other action through the act tool. */
export function checkSearchAct(actionType, args, { allowRefusals = false } = {}) {
	if (actionType === 'escape') check('escape', args, describe(actionType, args), allowRefusals);
	else check('act', { actionType, arguments: args }, describe(actionType, args), allowRefusals);
}

/** Checks one act as the obtain body does: every action goes through the act tool, escape included. */
export function checkObtainAct(actionType, args, { allowRefusals = false } = {}) {
	check('act', { actionType, arguments: args }, describe(actionType, args), allowRefusals);
}

function checkLook(args, allowRefusals) {
	const { pitch, survey } = args ?? {};
	check('lookAround', { centerYaw: 0, pitch, steps: 4, ticksPerStep: 2, survey }, describe('look', args), allowRefusals);
}

const CHECKS = Symbol('checks');

// Each method becomes an accessor, so a move a test assigns later (body.act = async (...) => ...) is checked too.
// A function carries the checks already on it, so wrapping again is a no-op.
function wrap(body, key, tag, checker) {
	const checked = (fn) => {
		if (typeof fn !== 'function' || fn[CHECKS]?.has(tag)) return fn;
		// Production body moves are async, so a refusal comes back as a rejected promise, never a synchronous throw.
		const wrapped = function checkedMove(...args) {
			try { checker(...args); } catch (error) { return Promise.reject(error); }
			return fn.apply(this, args);
		};
		wrapped[CHECKS] = new Set([...(fn[CHECKS] ?? []), tag]);
		return wrapped;
	};
	let current = checked(body[key]);
	// A key the fake never had stays out of Object.keys and spread copies until a test assigns it.
	const added = ADDED_KEYS.get(body) ?? new Set();
	ADDED_KEYS.set(body, added);
	if (!(key in body)) added.add(key);
	Object.defineProperty(body, key, { configurable: true, enumerable: !added.has(key), get: () => current,
		set: (fn) => { current = checked(fn); added.delete(key); Object.defineProperty(body, key, { enumerable: true }); } });
}
const ADDED_KEYS = new WeakMap();

function mark(body) {
	Object.defineProperty(body, CHECKED_BODY, { value: true, enumerable: false, configurable: true });
	return body;
}

/**
 * Wraps a fake search body in place (find, night cover, search danger, eyes, portal room) and returns it.
 * allowRefusals: for a test that sends a refused move on purpose; the move still rejects but does not fail the file.
 */
export function checkedSearchBody(body, { allowRefusals = false } = {}) {
	wrap(body, 'act', 'search act', (actionType, args) => checkSearchAct(actionType, args, { allowRefusals }));
	wrap(body, 'look', 'look', (args) => checkLook(args, allowRefusals));
	return mark(body);
}

/** Wraps a fake obtain body in place (obtain, kit habit, loot) and returns it. */
export function checkedObtainBody(body, { allowRefusals = false } = {}) {
	wrap(body, 'act', 'obtain act', (actionType, args) => checkObtainAct(actionType, args, { allowRefusals }));
	wrap(body, 'mine', 'mine', (args) => check('mine', args, describe('mine', args), allowRefusals));
	wrap(body, 'moveTo', 'moveTo', (args) => check('moveTo', args, describe('moveTo', args), allowRefusals));
	// keep goes past the tool to gather's own pickups, as the runtime's obtain body sends it.
	wrap(body, 'gather', 'gather', ({ itemIds, keep: _keep, ...args } = {}) => check('gather', { itemId: itemIds?.[0], ...args }, describe('gather', { itemIds, ...args }), allowRefusals));
	wrap(body, 'closeMenu', 'closeMenu', (args) => check('act', { actionType: 'menu_close', arguments: args }, describe('menu_close', args), allowRefusals));
	wrap(body, 'wearAgain', 'wearAgain', (args) => check('act', { actionType: 'equip_item', arguments: args }, describe('equip_item', args), allowRefusals));
	wrap(body, 'look', 'look', (args) => checkLook(args, allowRefusals));
	return mark(body);
}

// The body helpers, wrapping the body they are given on every call. checkedSearchFor and checkedRunObtain wrap another
// implementation the same way, for a test that loads one from another checkout (FIND_SEARCH_SOURCE, ASCENT_SOURCE).
export const checkedSearchFor = (impl) => (target, body, options) => impl(target, checkedSearchBody(body), options);
export const checkedRunObtain = (impl) => (target, body, stations) => impl(target, checkedObtainBody(body), stations);
export const searchFor = checkedSearchFor(searchForUnchecked);
export const runObtain = checkedRunObtain(runObtainUnchecked);
export const keepKit = (body, craft, options) => keepKitUnchecked(checkedObtainBody(body), craft, options);
export const lootChest = (body, cell, options) => lootChestUnchecked(checkedObtainBody(body), cell, options);
export const runAnvil = (args, body, options) => runAnvilUnchecked(args, checkedObtainBody(body), options);
export const runEnchant = (args, body, options) => runEnchantUnchecked(args, checkedObtainBody(body), options);
export const runBrew = (args, body, options) => runBrewUnchecked(args, checkedObtainBody(body), options);
export const followEyes = (target, body, options) => followEyesUnchecked(target, checkedSearchBody(body), options);
export const findPortalRoom = (body, options) => findPortalRoomUnchecked(checkedSearchBody(body), options);
export const pickUpThrownEye = (body, options) => pickUpThrownEyeUnchecked(checkedSearchBody(body), options);
export const runErrand = (tool, options) => runErrandUnchecked(tool, options.body ? { ...options, body: checkedSearchBody(options.body) } : options);
