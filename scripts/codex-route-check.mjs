#!/usr/bin/env node
// Whether a Codex game launched now would be refused for having no relay setting, as the headless launchers set it up
// (MINEAGEN_CODEX_ROUTE unset means "required"). Prints the reason on stdout and exits 2 when it would; prints nothing
// and exits 0 otherwise. The Windows launcher runs it before a Codex game's server starts.
import { codexRouteRefusal } from './run-headless-provider-matrix.mjs';

const refusal = codexRouteRefusal('codex');
if (refusal) {
	console.log(refusal);
	process.exitCode = 2;
}
