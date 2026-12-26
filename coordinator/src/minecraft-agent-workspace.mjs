import { createHash, randomUUID } from 'node:crypto';
import { chmod, mkdir, readFile, readdir, rename, rm, unlink, writeFile } from 'node:fs/promises';
import { homedir } from 'node:os';
import path from 'node:path';

import { applyWindowsOwnerOnlyDacl } from './private-artifact-permissions.mjs';
import { crossingEnabled, goInEnabled } from './portal-readiness.mjs';
import { getSwitch } from './switches.mjs';

const AGENTS_TEMPLATE = 'AGENTS.md';
const SKILL_TEMPLATE = path.join('.codex', 'skills', 'minecraft-control', 'SKILL.md');
const CONTROL_REFERENCE_TEMPLATE = path.join('.codex', 'skills', 'minecraft-control', 'references', 'control-reference.md');
// The in-game instructions as portal.door and prep.rulesOff change them: the workspace copy swaps these sentences,
// so an arm's saved workspace AGENTS.md shows what that arm read.
const KIT_RULE = 'Stock cooked food before mining. Aim for full iron and a shield before lighting. Follow now.route at the portal. If ready, cross safely, step clear and guard the exit. Skip supply trips.';
const FULL_KIT_RULE = 'Before entering the Nether, including after a death, wear an iron-or-better helmet, chestplate, leggings and boots, equip a shield in the off hand, and stock 16–32 cooked food or at least 128 prepared food points.';
const DOOR_FOOD = 'cross with the food you carry: cook raw meat you hold if a furnace is at hand, and with no food at all take one meal from animals already in view. Never leave a lit portal to hunt.';
const DOOR_RULE = `Before entering the Nether, including after a death, wear an iron-or-better helmet, chestplate, leggings and boots and equip a shield in the off hand, then ${DOOR_FOOD}`;
const DOOR_ONLY_RULE = `At a lit portal, ${DOOR_FOOD}`;
const KIT_IRON = ' Casting tools and armour take 35 iron with the shield.';
const KIT_FOLLOW = ' Follow kit preparation returned by the portal walk.';
// portal.goIn: what comes before lighting stays; at the lit portal nothing is fetched.
const GO_IN_RULE = 'Stock cooked food before mining. Aim for full iron and a shield before lighting. A lit portal means go in: put on armour you carry, heal, then cross as you are, step clear and guard the exit. Never leave a lit portal to fetch armour or food. After a death re-kit first.';
const HUNGER_RULE = 'At hunger or health <=14/20, eat or get food before moving on.';
const HUNGER_NEAR = 'At hunger or health <=14/20, eat carried food or get nearby food, then resume.';

export function agentInstructions(text, environment = process.env) {
	const door = getSwitch('portal.door', environment).value;
	const rulesOff = getSwitch('prep.rulesOff', environment).value;
	const goIn = goInEnabled(environment);
	if (crossingEnabled(environment) && !goIn) return text;
	if (!goIn && !door && !rulesOff) return text.replace(KIT_RULE, FULL_KIT_RULE);
	const swap = (from, to) => {
		if (!text.includes(from)) throw new Error(`AGENTS.md no longer holds the sentence portal.door or prep.rulesOff replaces: ${from.slice(0, 60)}`);
		text = text.replace(from, to);
	};
	if (goIn) {
		swap(KIT_RULE, GO_IN_RULE);
		return text;
	}
	swap(HUNGER_RULE, HUNGER_NEAR);
	if (!rulesOff) swap(KIT_RULE, DOOR_RULE);
	else {
		swap(KIT_RULE + ' ', door ? `${DOOR_ONLY_RULE} ` : '');
		swap(KIT_IRON, '');
		swap(KIT_FOLLOW, '');
	}
	return text;
}

// codexConfig ({ top, tables }) adds a model route to the isolated config, as decision-eval does with the operator's relay.
const permissionsConfig = (workspaceRoot, codexConfig = null) => `${codexConfig?.top ?? ''}default_permissions = "minecraft"

[permissions.minecraft.filesystem]
":root" = "deny"
":minimal" = "read"
${JSON.stringify(workspaceRoot)} = "read"

[permissions.minecraft.network]
enabled = false
${codexConfig?.tables ?? ''}`;

export class MinecraftAgentWorkspace {
	#refresh = Promise.resolve();
	#preparationSignal = null;
	#codexHomeSanitized = false;
	#lastSyncedSourceAuthHash = undefined;
	// The isolated login of each account switched away from, so a switch back resumes its own refreshed tokens.
	#leftAccountAuth = new Map();
	// Only a move to another sign-in folder (account failover) lets a different account replace the isolated login.
	#lastSourceHome = undefined;
	// Each DACL repair starts PowerShell, so the home is secured once per instance; files created there inherit its owner-only entry.
	#codexHomeSecured = false;
	#authSecured = false;

	constructor({ root, templateRoot, codexConfig = null }, dependencies = {}) {
		if (typeof root !== 'string' || root.trim().length === 0) {
			throw new TypeError('minecraft agent workspace root must be a nonblank path');
		}
		if (typeof templateRoot !== 'string' || templateRoot.trim().length === 0) {
			throw new TypeError('minecraft agent workspace template root must be a nonblank path');
		}

		this.root = path.resolve(root);
		this.templateRoot = path.resolve(templateRoot);
		this.codexHome = path.join(this.root, '.codex-home');
		if (codexConfig !== null && (typeof codexConfig?.top !== 'string' || typeof codexConfig?.tables !== 'string')) {
			throw new TypeError('codexConfig must be { top, tables } TOML text');
		}
		this.codexConfig = codexConfig;
		this.sourceCodexHome = typeof dependencies.sourceCodexHome === 'string' && dependencies.sourceCodexHome.trim() !== ''
			? path.resolve(dependencies.sourceCodexHome)
			: typeof process.env.CODEX_HOME === 'string' && process.env.CODEX_HOME.trim() !== ''
				? path.resolve(process.env.CODEX_HOME)
				: path.join(homedir(), '.codex');
		this.fs = {
			mkdir,
			readFile,
			readdir,
			writeFile,
			rename,
			rm,
			unlink,
			chmod,
			...(dependencies.fs ?? {}),
		};
		// Windows chmod cannot express owner-only access, so credential paths get an explicit owner-only DACL.
		this.platform = dependencies.platform ?? process.platform;
		this.secureWindowsPath = dependencies.secureWindowsPath
			?? ((target, directory) => applyWindowsOwnerOnlyDacl(target, directory, dependencies.windowsAcl ?? {}));
	}

	prepare({ sourceCodexHome, signal } = {}) {
		if (sourceCodexHome !== undefined && (typeof sourceCodexHome !== 'string' || sourceCodexHome.trim() === '')) {
			throw new TypeError('sourceCodexHome must be a nonblank path when provided');
		}
		const refresh = this.#refresh.then(async () => {
			this.#preparationSignal = signal;
			try {
				signal?.throwIfAborted();
				return await this.#prepare(sourceCodexHome);
			} finally { this.#preparationSignal = null; }
		});
		this.#refresh = refresh.catch(() => {});
		return refresh;
	}

	async #operation(method, ...args) {
		const signal = this.#preparationSignal;
		signal?.throwIfAborted();
		const pending = this.fs[method](...args);
		// Keep file mutations serialized until the OS operation settles; aborting a Promise does not cancel a rename.
		const result = signal && ['readFile', 'readdir', 'mkdir'].includes(method)
			? await abandonablePreparationRead(pending, signal)
			: await pending;
		signal?.throwIfAborted();
		return result;
	}

	async #prepare(sourceCodexHome) {
		const workspaceRoot = path.join(this.root, 'workspace');
		const skillRoot = path.join(workspaceRoot, '.codex', 'skills', 'minecraft-control');
		await this.#operation('mkdir', skillRoot, { recursive: true });
		await this.#operation('mkdir', this.codexHome, { recursive: true });
		await this.#operation('chmod', this.codexHome, 0o700);
		if (!this.#codexHomeSecured) {
			await this.#securePrivate(this.codexHome, true);
			this.#codexHomeSecured = true;
		}
		if (!this.#codexHomeSanitized) {
			await this.#wipeNonAuthFiles();
			const savedHash = (await this.#readOptionalAuth(path.join(this.root, '.auth-source.sha256')))?.trim();
			this.#lastSyncedSourceAuthHash = savedHash === 'missing' ? null : /^[a-f0-9]{64}$/.test(savedHash ?? '') ? savedHash : undefined;
			this.#lastSourceHome = (await this.#readOptionalAuth(path.join(this.root, '.auth-source-home')))?.trim() || undefined;
			this.#codexHomeSanitized = true;
		}
		await this.#syncAuth(sourceCodexHome);
		// Repairs an auth.json this instance has not secured yet and verifies a freshly written one.
		const isolatedAuth = path.join(this.codexHome, 'auth.json');
		if (this.platform === 'win32' && !this.#authSecured && await this.#readOptionalAuth(isolatedAuth) !== null) {
			await this.#securePrivate(isolatedAuth, false);
			this.#authSecured = true;
		}
		await this.#replaceContent(permissionsConfig(workspaceRoot, this.codexConfig), path.join(this.codexHome, 'config.toml'), 0o600);
		const instructions = agentInstructions(await this.#readTemplate(AGENTS_TEMPLATE));
		const skillInstructions = await this.#readTemplate(SKILL_TEMPLATE);
		await this.#replace(AGENTS_TEMPLATE, path.join(workspaceRoot, AGENTS_TEMPLATE), instructions);
		await this.#replace(SKILL_TEMPLATE, path.join(skillRoot, 'SKILL.md'), skillInstructions);
		// References remain readable within the same dedicated capability root,
		// without joining the always-loaded instructions or widening permissions.
		const controlReference = await this.#readOptionalTemplate(CONTROL_REFERENCE_TEMPLATE);
		if (controlReference !== null) {
			await this.#operation('mkdir', path.join(skillRoot, 'references'), { recursive: true });
			await this.#replace(CONTROL_REFERENCE_TEMPLATE, path.join(skillRoot, 'references', 'control-reference.md'), controlReference);
		}
		return {
			cwd: workspaceRoot,
			codexHome: this.codexHome,
			permissionProfile: 'minecraft',
			instructions,
			skillInstructions,
			selectedCapabilityRoots: [{
				id: 'minecraft-control',
				location: { type: 'environment', environmentId: 'local', path: skillRoot },
			}],
		};
	}

	/** Writes isolated auth; the temporary inherits the secured home's owner-only entry and the result is verified after. */
	async #replaceCredential(content, destination) {
		await this.#replaceContent(content, destination, 0o600);
		this.#authSecured = false;
	}

	async #securePrivate(target, directory) {
		if (this.platform !== 'win32') return;
		this.#preparationSignal?.throwIfAborted();
		await this.secureWindowsPath(target, directory);
	}

	async #wipeNonAuthFiles() {
		for (const entry of await this.#operation('readdir', this.codexHome, { withFileTypes: true })) {
			if (entry.name !== 'auth.json') await this.#operation('rm', path.join(this.codexHome, entry.name), { recursive: true, force: true });
		}
	}

	async #readOptionalAuth(authPath) {
		try {
			return await this.#operation('readFile', authPath, 'utf8');
		} catch (error) {
			if (error?.code !== 'ENOENT') throw error;
			return null;
		}
	}

	async #syncAuth(sourceCodexHome = this.sourceCodexHome) {
		const source = path.resolve(sourceCodexHome);
		await this.#syncAuthFrom(source, this.#lastSourceHome !== undefined && this.#lastSourceHome !== source);
		// The folder is written down only once it has changed, so a restarted coordinator still knows a switch happened.
		if (this.#lastSourceHome !== undefined && this.#lastSourceHome !== source) {
			await this.#replaceContent(`${source}\n`, path.join(this.root, '.auth-source-home'), 0o600);
		}
		this.#lastSourceHome = source;
	}

	async #syncAuthFrom(source, switchedHome) {
		const destination = path.join(this.codexHome, 'auth.json');
		if (source === path.resolve(this.codexHome)) {
			this.#lastSyncedSourceAuthHash = authHash(await this.#readOptionalAuth(destination));
			return;
		}
		const sourceContent = await this.#readOptionalAuth(path.join(source, 'auth.json'));
		const isolatedContent = await this.#readOptionalAuth(destination);
		const sourceHash = authHash(sourceContent);
		const isolatedHash = authHash(isolatedContent);
		if (isolatedContent == null) {
			if (sourceContent != null) {
				await this.#commitSourceAuthHash(sourceHash, () => this.#replaceCredential(sourceContent, destination));
			}
			return;
		}
		if (sourceContent == null) {
			await this.#commitSourceAuthHash(null, async () => {
				if (this.#lastSyncedSourceAuthHash !== undefined && isolatedHash === this.#lastSyncedSourceAuthHash) await this.#operation('rm', destination, { force: true });
			});
			return;
		}
		// Account failover pointed the workspace at another sign-in folder: the old account's isolated login is replaced.
		const sourceAccount = authAccount(sourceContent);
		const isolatedAccount = authAccount(isolatedContent);
		if (switchedHome && sourceAccount !== null && isolatedAccount !== null && sourceAccount !== isolatedAccount) {
			const kept = this.#leftAccountAuth.get(sourceAccount);
			const content = kept !== undefined && hasNewerSourceAuth(kept, sourceContent) ? kept : sourceContent;
			await this.#commitSourceAuthHash(sourceHash, () => this.#replaceCredential(content, destination));
			this.#leftAccountAuth.set(isolatedAccount, isolatedContent);
			this.#leftAccountAuth.delete(sourceAccount);
			return;
		}
		// Both homes may refresh the same login independently: prefer the more recent refresh.
		if (hasNewerSourceAuth(sourceContent, isolatedContent)) {
			await this.#commitSourceAuthHash(sourceHash, () => this.#replaceCredential(sourceContent, destination));
			return;
		}
		// With no baseline, keep independently refreshed auth unless the source is
		// demonstrably newer for the same account.
		if (this.#lastSyncedSourceAuthHash === undefined) return this.#commitSourceAuthHash(sourceHash);
		if (sourceHash === this.#lastSyncedSourceAuthHash) return;
		if (isolatedHash === this.#lastSyncedSourceAuthHash) {
			await this.#commitSourceAuthHash(sourceHash, () => this.#replaceCredential(sourceContent, destination));
		}
	}

	async #commitSourceAuthHash(hash, mutate = async () => {}) {
		const signal = this.#preparationSignal;
		signal?.throwIfAborted();
		// Once this commit starts, finish durable and in-memory bookkeeping before surfacing cancellation, or a successful auth
		// rename looks like an independent login on retry.
		this.#preparationSignal = null;
		try {
			await mutate();
			await this.#rememberSourceAuthHash(hash);
		} finally {
			this.#preparationSignal = signal;
		}
		// I/O errors propagate directly; cancellation is deferred only on success.
		signal?.throwIfAborted();
	}

	async #rememberSourceAuthHash(hash) {
		await this.#replaceContent(`${hash ?? 'missing'}\n`, path.join(this.root, '.auth-source.sha256'), 0o600);
		this.#lastSyncedSourceAuthHash = hash;
	}

	async #readTemplate(template) {
		return this.#operation('readFile', path.join(this.templateRoot, template), 'utf8');
	}

	async #readOptionalTemplate(template) {
		try {
			return await this.#readTemplate(template);
		} catch (error) {
			if (error?.code !== 'ENOENT') throw error;
			return null;
		}
	}

	async #replace(template, destination, content = undefined) {
		content ??= await this.#readTemplate(template);
		return this.#replaceContent(content, destination, 0o644);
	}

	async #replaceContent(content, destination, mode) {
		try {
			if (await this.#operation('readFile', destination, 'utf8') === content) return;
		} catch (error) {
			if (error?.code !== 'ENOENT') throw error;
		}
		const temporary = path.join(
			path.dirname(destination),
			`.${path.basename(destination)}.${process.pid}.${randomUUID()}.tmp`,
		);
		let replaced = false;
		try {
			await this.#operation('writeFile', temporary, content, 'utf8');
			await this.#operation('chmod', temporary, mode);
			try {
				await this.#operation('rename', temporary, destination);
			} catch (error) {
				if (!['EEXIST', 'EPERM'].includes(error?.code)) throw error;
				await this.#operation('rm', destination, { force: true });
				await this.#operation('rename', temporary, destination);
			}
			replaced = true;
		} finally {
			if (!replaced) await this.fs.unlink(temporary).catch(() => {});
		}
	}
}

function abandonablePreparationRead(pending, signal) {
	let abort;
	return new Promise((resolve, reject) => {
		abort = () => reject(signal.reason);
		signal.addEventListener('abort', abort, { once: true });
		// Observe eventual rejection even if the operating-system read outlives us.
		Promise.resolve(pending).then(resolve, reject);
		if (signal.aborted) abort();
	}).finally(() => signal.removeEventListener('abort', abort));
}

function authHash(content) {
	return content === null ? null : createHash('sha256').update(content).digest('hex');
}

function authAccount(content) {
	try {
		const account = JSON.parse(content)?.tokens?.account_id;
		return typeof account === 'string' && account.length > 0 ? account : null;
	} catch {
		return null;
	}
}

function hasNewerSourceAuth(sourceContent, isolatedContent) {
	try {
		const source = JSON.parse(sourceContent);
		const isolated = JSON.parse(isolatedContent);
		const sourceAccount = source?.tokens?.account_id;
		const isolatedAccount = isolated?.tokens?.account_id;
		if (typeof sourceAccount !== 'string' || !sourceAccount || sourceAccount !== isolatedAccount
			|| source?.auth_mode !== isolated?.auth_mode) return false;
		const sourceRefresh = Date.parse(source.last_refresh);
		const isolatedRefresh = Date.parse(isolated.last_refresh);
		return Number.isFinite(sourceRefresh) && Number.isFinite(isolatedRefresh) && sourceRefresh > isolatedRefresh;
	} catch {
		return false;
	}
}
