#!/usr/bin/env node
// Prints one line per gameplay switch: name, environment variable, side, default. A switch without a variable shows its -D property.
//   node scripts/list-switches.mjs [NAME...]
import { SWITCHES } from '../coordinator/src/switches.mjs';

const wanted = process.argv.slice(2);
const unknown = wanted.filter((name) => !SWITCHES.some((item) => item.name === name));
if (unknown.length > 0) {
	console.error(`unknown switch ${unknown.join(' ')}`);
	process.exit(1);
}
const shown = (value) => (value === true ? 'on' : value === false ? 'off' : value);
for (const item of SWITCHES) {
	if (wanted.length === 0 || wanted.includes(item.name)) console.log(`${item.name} ${item.env ?? `-D${item.property}`} ${item.side} ${shown(item.default)}`);
}
