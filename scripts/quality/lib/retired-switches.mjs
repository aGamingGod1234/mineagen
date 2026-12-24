import { pathToFileURL } from 'node:url';

// Switches the mod no longer reads. A run that still sets one to what it no longer does would play the ordinary way under
// the wrong label, so the launchers refuse it before a server starts. A value that names today's behaviour is let through.
// To play an old build with its switch, run that build's own checkout. Result files from before still name these switches
// (switch-record.mjs reads them as text).
const RETIRED = {
	'fight.forestHunt': { keeps: ['false'], now: 'removed' },
	'fight.skipUnreachable': { keeps: ['true'], now: 'always on' },
	'fight.spawnerHoldOpen': { keeps: ['true'], now: 'always on' },
	'frame.clearLine': { keeps: ['false', 'off'], now: 'removed', env: 'MINEAGEN_FRAME_CLEAR_LINE' },
	'orders.ledger': { keeps: ['false', 'off'], now: 'removed', env: 'MINEAGEN_ORDERS_LEDGER' },
	'wake.respawnLead': { keeps: ['false', 'off'], now: 'removed', env: 'MINEAGEN_WAKE_RESPAWN_LEAD' },
};
const JVM_OPTION_VARIABLES = ['REPLAY_JAVA_OPTS', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'];

/** Throws when a flag or variable a server would start with asks for a retired switch's old behaviour. */
export function refuseRetiredSwitches({ env = process.env, jvmArgs = [] } = {}) {
	const flags = [...jvmArgs, ...JVM_OPTION_VARIABLES.flatMap(name => String(env[name] ?? '').split(/\s+/))];
	for (const [name, { keeps, now, env: variable }] of Object.entries(RETIRED)) {
		const refuse = given => { throw new Error(`${given} does nothing: the ${name} switch is retired (${now}). Drop it, or run an older build from its own checkout.`); };
		for (const flag of flags) {
			const [key, ...value] = flag.split('=');
			if (key === `-Dmineagen.${name}` && !keeps.includes(value.join('=').toLowerCase())) refuse(flag);
		}
		const set = variable && env[variable]?.trim();
		if (set && !keeps.includes(set.toLowerCase())) refuse(`${variable}=${set}`);
	}
}

// Neither setting selects a behaviour. Reject both values in explicit arms, without changing how old records
// are parsed or treating an unrelated variable inherited from the parent shell as an arm setting.
export const RETIRED_ARM_VARIABLES = ['MINEAGEN_NETHER_TABLE_RECOVERY', 'MINEAGEN_REFLEX_AIR_UNDER_LEDGE', 'MINEAGEN_CAVE_FIRST',
	'MINEAGEN_LAVA_STAIRS', 'MINEAGEN_FIND_HEARD_LAVA', 'MINEAGEN_EYES_PICKUP', 'MINEAGEN_KIT_SHIELD_PLANKS', 'MINEAGEN_END_FALL_CATCH',
	'MINEAGEN_SKILLS_ORDER_KEEPS_ORE', 'MINEAGEN_SKILLS_ORDER_KEEPS_DIP'];
export function refuseRetiredArmSwitches({ env, jvmArgs }) {
	for (const key of RETIRED_ARM_VARIABLES) {
		if (Object.hasOwn(env, key)) throw new Error(`${key} does nothing in this build. Drop it from the comparison.`);
	}
	refuseRetiredSwitches({ env, jvmArgs });
}

// The Python and PowerShell room validators inherit JVM options from their environment.
if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) refuseRetiredSwitches();
