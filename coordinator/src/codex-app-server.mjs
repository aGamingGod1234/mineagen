import { createCredentialLineRedactor } from './provider-key-redaction.mjs';
import { EventEmitter } from 'node:events';
import { execFile as nodeExecFile, spawnSync } from 'node:child_process';
import { copyFileSync, existsSync, mkdirSync, readdirSync, renameSync, statSync, unlinkSync } from 'node:fs';
import path from 'node:path';

import { DEFAULT_CHILD_STOP_TIMEOUT_MS, terminateChildProcess, spawnOwnedProcess as spawn } from './child-process-lifecycle.mjs';
import { JsonlDecoder, encodeJsonLine } from './jsonl.mjs';
import { createProviderChildEnvironment, environmentValue, findNpmEntrypointBesideShim } from './provider-environment.mjs';
import { defaultCodexUsageMirror } from './codex-usage-mirror.mjs';
import { sanitizeDiagnosticErrorCode, sanitizeDiagnosticErrorMessage, sanitizeDiagnosticText } from './diagnostic-sanitizer.mjs';

const APP_SERVER_MAX_LINE_BYTES = 4 * 1_024 * 1_024;
const DEFAULT_REQUEST_TIMEOUT_MS = 15_000;
const MAX_TIMED_OUT_REQUEST_IDS = 1_024;
const PROFILE_VALUE_PATTERN = /^[A-Za-z0-9._-]+$/;
const DESKTOP_RUNTIME_EXECUTABLES = Object.freeze([
	'codex.exe',
	'codex-code-mode-host.exe',
	'codex-command-runner.exe',
	'codex-windows-sandbox-setup.exe',
]);

export class CodexProtocolError extends Error {
	constructor(code, message, options) {
		super(message, options);
		this.name = 'CodexProtocolError';
		this.code = code;
	}
}

// codexErrorInfo values that mean the account's allowance is used up: plan usage, request rate, or an API spend cap.
const ALLOWANCE_ERROR_INFO = new Set(['usageLimitExceeded', 'rateLimitExceeded', 'apiKeySpendLimitExceeded', 'projectSpendLimitExceeded', 'organizationSpendLimitExceeded']);
const HTTP_ERROR_INFO_KEYS = Object.freeze(['httpConnectionFailed', 'responseStreamConnectionFailed', 'responseStreamDisconnected', 'responseTooManyFailedAttempts']);

function codexErrorHttpStatus(info) {
	if (info === null || typeof info !== 'object' || Array.isArray(info)) return null;
	for (const key of HTTP_ERROR_INFO_KEYS) if (Number.isSafeInteger(info[key]?.httpStatusCode)) return info[key].httpStatusCode;
	return null;
}

/** A used-up allowance by the provider's typed error (codexErrorInfo), never by its prose. */
export function isCodexAllowanceError(info) {
	return ALLOWANCE_ERROR_INFO.has(info) || codexErrorHttpStatus(info) === 429;
}

/** The provider itself is in trouble (overloaded, HTTP 5xx), so asking again at once only adds to it. */
export function isCodexRefusal(info) {
	return info === 'serverOverloaded' || info === 'internalServerError' || codexErrorHttpStatus(info) >= 500;
}

function noConnection(info) {
	return info !== null && typeof info === 'object' && codexErrorHttpStatus(info) === null
		&& (Object.hasOwn(info, 'httpConnectionFailed') || Object.hasOwn(info, 'responseStreamConnectionFailed'));
}

/**
 * The error for a failed Codex turn. It keeps the provider's typed codexErrorInfo and names the two failures no retry
 * can fix soon: RATE_LIMITED and PROVIDER_NOT_AUTHENTICATED. PROVIDER_UNAVAILABLE with `providerRefused` passes by
 * itself but wants a wait (provider-wait.mjs). Anything else stays TURN_FAILED.
 */
export function codexTurnError(turnError, fallbackMessage) {
	const info = turnError?.codexErrorInfo ?? null;
	const code = isCodexAllowanceError(info) ? 'RATE_LIMITED'
		: info === 'unauthorized' || codexErrorHttpStatus(info) === 401 ? 'PROVIDER_NOT_AUTHENTICATED'
			: isCodexRefusal(info) || noConnection(info) ? 'PROVIDER_UNAVAILABLE'
				: 'TURN_FAILED';
	const message = typeof turnError?.message === 'string' && turnError.message.length > 0 ? turnError.message : fallbackMessage;
	const error = new CodexProtocolError(code, message);
	error.codexErrorInfo = info;
	if (code === 'RATE_LIMITED') error.rateLimited = true;
	if (code === 'PROVIDER_UNAVAILABLE') error.providerRefused = true;
	return error;
}

export function buildCodexArgs(config) {
	const model = profileValue(config.model, 'model');
	const effort = profileValue(config.reasoningEffort, 'reasoningEffort');
	const serviceTier = profileValue(config.serviceTier, 'serviceTier');
	return [
		'app-server', '--stdio',
		'-c', `model="${model}"`,
		'-c', `model_reasoning_effort="${effort}"`,
		'-c', 'model_reasoning_summary="detailed"',
		'-c', `service_tier="${serviceTier}"`,
		// Fast and Ultrafast are paid speed tiers; neither may switch on behind an explicit service_tier.
		'-c', 'features.fast_mode=false',
		'-c', 'features.ultrafast_mode=false',
		'-c', 'mcp_servers={}',
		'-c', 'project_doc_max_bytes=0',
		'-c', 'features.apps=false',
		'-c', 'features.browser_use=false',
		'-c', 'features.computer_use=false',
		'-c', 'features.goals=false',
		'-c', 'features.hooks=false',
		'-c', 'features.image_generation=false',
		'-c', 'features.multi_agent=false',
		'-c', 'features.plugins=false',
		'-c', 'features.skill_search=false',
		'-c', 'features.shell_tool=false',
		'-c', 'features.unified_exec=false',
		'-c', 'features.view_image=false',
		'-c', 'features.sleep_tool=false',
		// The skill list names every user and bundled skill on the machine in each call; the Minecraft skill is inlined.
		'-c', 'skills.include_instructions=false',
		'-c', 'skills.bundled.enabled=false',
	];
}

/**
 * The app-server's -c settings for a one-shot `codex exec` (the rubric judges). Both commands reject unknown keys.
 * Model capabilities come from the catalogue. Only the requested summary style belongs on the command line.
 * codexCommandPrefix keeps only what starts the CLI itself (a Windows npm entrypoint, say) from a resolved app-server
 * launch: the launch may add app-server-only settings after buildCodexArgs (with OPENAI_API_KEY set, for one).
 */
export function codexCommandPrefix(args) {
	const at = args.indexOf('app-server');
	return at < 0 ? [] : args.slice(0, at);
}

export function buildCodexExecConfigArgs(config) {
	return buildCodexArgs(config).slice(2);
}

// The longest step limit (obtain, 30 min) plus the margin the Claude tool timeout uses; a test ties it to every step limit.
export const CODE_MODE_EXEC_YIELD_MS = 1_860_000;

// In code mode the model reaches our tools through an exec script. A script still running at the 30 s default yield
// costs the model a `wait` call every 10 s, and an early turn end there drops the step's result. A steer still
// interrupts the script at once. The launch profile carries the codex.longExecYield switch, read once from the
// coordinator's environment in dynamic-main, because Codex itself gets a filtered environment that drops it.
export function codexExecYieldArgs(config) {
	return config?.longExecYield === true
		? ['-c', `features.code_mode.default_exec_yield_time_ms=${CODE_MODE_EXEC_YIELD_MS}`]
		: [];
}

export function resolveCodexLaunch(config, dependencies = {}) {
	const platform = dependencies.platform ?? process.platform;
	const environment = createProviderChildEnvironment(
		'codex',
		dependencies.env ?? config.environment ?? process.env,
		config.bridgeSecretEnvironmentVariable,
	);
	const args = [...buildCodexArgs(config), ...codexExecYieldArgs(config)];
	// The app-server does not honor CODEX_API_KEY like `codex exec`. Its login RPC is memory-only here.
	if (environmentValue(environment, 'OPENAI_API_KEY') !== null) args.push('-c', 'cli_auth_credentials_store="ephemeral"');
	const nodeExecutable = dependencies.execPath ?? process.execPath;
	const pathExists = dependencies.existsSync ?? existsSync;
	if (platform === 'win32') {
		const entrypoint = codexNpmEntrypoint(environment, { platform, existsSync: pathExists });
		if (entrypoint !== null) return { command: nodeExecutable, args: [entrypoint, ...args], environment };
	}
	if (platform === 'win32') {
		const desktopCli = cacheInstalledCodexDesktopCli(environment, dependencies);
		if (desktopCli !== null) {
			return { command: desktopCli, args, environment };
		}
	}
	return { command: 'codex', args, environment };
}

/**
 * resolveCodexLaunch for callers on the event loop: the Windows package lookup runs asynchronously first and its
 * result is passed in, so resolveCodexLaunch never falls back to spawnSync. The launch is identical.
 */
export async function resolveCodexLaunchAsync(config, dependencies = {}) {
	const discovery = pendingWindowsPackageDiscovery(config, dependencies);
	if (discovery === null) return resolveCodexLaunch(config, dependencies);
	return resolveCodexLaunch(config, { ...dependencies, windowsPackageLocations: await discovery });
}

// The asynchronous package lookup resolveCodexLaunch would otherwise make with spawnSync, or null when it would not make one.
function pendingWindowsPackageDiscovery(config, dependencies) {
	if (dependencies.windowsPackageLocations !== undefined) return null;
	const platform = dependencies.platform ?? process.platform;
	if (platform !== 'win32') return null;
	const environment = createProviderChildEnvironment(
		'codex',
		dependencies.env ?? config.environment ?? process.env,
		config.bridgeSecretEnvironmentVariable,
	);
	if (codexNpmEntrypoint(environment, { platform, existsSync: dependencies.existsSync ?? existsSync }) !== null) return null;
	if (!desktopDiscoveryQueriesPackages(environment)) return null;
	return discoverCodexWindowsPackageLocations(environment, { execFile: dependencies.execFile ?? nodeExecFile, signal: dependencies.signal });
}

const CODEX_NPM_ENTRYPOINT = Object.freeze(['@openai', 'codex', 'bin', 'codex.js']);
const WINDOWS_PACKAGE_LOCATION_COMMAND = "$package = Get-AppxPackage -Name OpenAI.Codex | Sort-Object Version -Descending | Select-Object -First 1; if ($package) { [Console]::Out.Write($package.InstallLocation) }";
const WINDOWS_PACKAGE_LOCATION_ARGS = Object.freeze(['-NoProfile', '-NonInteractive', '-Command', WINDOWS_PACKAGE_LOCATION_COMMAND]);
const WINDOWS_PACKAGE_LOCATION_OPTIONS = Object.freeze({ encoding: 'utf8', maxBuffer: 64 * 1_024, timeout: 5_000, windowsHide: true });

/**
 * The npm Codex entrypoint that Node can run directly on Windows: the default npm prefix
 * first, then the package beside a codex.cmd shim on PATH (custom prefixes). Null when absent.
 */
export function codexNpmEntrypoint(environment, { platform = process.platform, existsSync: pathExists = existsSync } = {}) {
	if (platform !== 'win32') return null;
	const appData = windowsEnvironmentValue(environment, 'APPDATA');
	if (appData !== null) {
		const entrypoint = path.join(appData, 'npm', 'node_modules', ...CODEX_NPM_ENTRYPOINT);
		if (pathExists(entrypoint)) return entrypoint;
	}
	return findNpmEntrypointBesideShim('codex', CODEX_NPM_ENTRYPOINT, environment, { platform, existsSync: pathExists });
}

/**
 * Asynchronous twin of the PowerShell package lookup used by resolveCodexLaunch, so callers on the event loop
 * (the CLI health probe) can pass the result as `windowsPackageLocations` and never block on spawnSync.
 */
export function discoverCodexWindowsPackageLocations(environment, { execFile = nodeExecFile, signal } = {}) {
	return new Promise((resolve) => {
		try {
			// An aborted lookup kills PowerShell and reports no registered package, as a failed one does.
			if (signal?.aborted) { resolve([]); return; }
			execFile('powershell.exe', [...WINDOWS_PACKAGE_LOCATION_ARGS], { ...WINDOWS_PACKAGE_LOCATION_OPTIONS, env: environment, ...(signal === undefined ? {} : { signal }) }, (error, stdout) => {
				if (error || typeof stdout !== 'string') { resolve([]); return; }
				const location = stdout.trim();
				resolve(location.length === 0 ? [] : [location]);
			});
		} catch {
			resolve([]);
		}
	});
}

function desktopProgramFiles(environment) {
	return windowsEnvironmentValue(environment, 'ProgramFiles')
		?? windowsEnvironmentValue(environment, 'ProgramW6432')
		?? inferredProgramFiles(environment);
}

// Mirrors the early exits of cacheInstalledCodexDesktopCli that come before its package lookup.
function desktopDiscoveryQueriesPackages(environment) {
	const localAppDataRoots = candidateLocalAppDataRoots(environment);
	if (desktopProgramFiles(environment) === null || localAppDataRoots.length === 0) return false;
	return localAppDataRoots.every((localAppData) => findCompleteCachedDesktopCli(localAppData) === null);
}

function cacheInstalledCodexDesktopCli(environment, dependencies = {}) {
	const programFiles = desktopProgramFiles(environment);
	const localAppDataRoots = candidateLocalAppDataRoots(environment);
	if (programFiles === null || localAppDataRoots.length === 0) {
		try { console.error('[codex] Installed desktop CLI discovery skipped: Windows profile directories are unavailable'); } catch { /* discovery diagnostics are best effort */ }
		return null;
	}
	for (const localAppData of localAppDataRoots) {
		const cachedCli = findCompleteCachedDesktopCli(localAppData);
		if (cachedCli !== null) return cachedCli;
	}
	const localAppData = localAppDataRoots[0];
	const windowsApps = path.join(programFiles, 'WindowsApps');
	try {
		const registeredLocations = dependencies.windowsPackageLocations
			?? discoverWindowsPackageLocations(environment, dependencies.spawnSync ?? spawnSync);
		const registeredCandidates = registeredLocations
			.map(candidateFromPackageLocation)
			.filter((candidate) => candidate !== null);
		const scannedCandidates = registeredCandidates.length > 0 ? [] : readdirSync(windowsApps, { withFileTypes: true })
			.filter((entry) => entry.isDirectory() && /^OpenAI\.Codex_[0-9]+(?:\.[0-9]+){3}_x64__2p2nqsd0c76g0$/.test(entry.name))
			.map((entry) => candidateFromPackageLocation(path.join(windowsApps, entry.name)))
			.filter((candidate) => candidate !== null);
		const candidates = [...registeredCandidates, ...scannedCandidates]
			.filter((candidate) => DESKTOP_RUNTIME_EXECUTABLES.every((name) => existsSync(path.join(candidate.resources, name))))
			.sort((left, right) => compareNumericVersions(right.version, left.version));
		for (const candidate of candidates) {
			const sources = DESKTOP_RUNTIME_EXECUTABLES.map((name) => ({
				name,
				path: path.join(candidate.resources, name),
				size: statSync(path.join(candidate.resources, name)).size,
			}));
			if (sources.some(({ size }) => size <= 0)) continue;
			const cacheDirectory = path.join(localAppData, 'Mineagen', 'codex-runtime', candidate.version);
			const cachedCli = path.join(cacheDirectory, 'codex.exe');
			mkdirSync(cacheDirectory, { recursive: true });
			for (const source of sources) {
				const cached = path.join(cacheDirectory, source.name);
				if (existsSync(cached) && statSync(cached).size === source.size) continue;
				const staging = `${cached}.staging-${process.pid}`;
				if (existsSync(staging)) unlinkSync(staging);
				copyFileSync(source.path, staging);
				if (existsSync(cached)) unlinkSync(cached);
				renameSync(staging, cached);
			}
			return cachedCli;
		}
	} catch (error) {
		const code = sanitizeDiagnosticErrorCode(error, { fallback: 'FILESYSTEM_ERROR', maxBytes: 64 });
		const message = sanitizeDiagnosticErrorMessage(error, { fallback: 'unknown filesystem error', maxBytes: 3_840 });
		try { console.error(`[codex] Installed desktop CLI discovery failed (${code}): ${message}`); } catch { /* discovery diagnostics are best effort */ }
		return null;
	}
	return null;
}

function findCompleteCachedDesktopCli(localAppData) {
	const cacheRoot = path.join(localAppData, 'Mineagen', 'codex-runtime');
	try {
		const versions = readdirSync(cacheRoot, { withFileTypes: true })
			.filter((entry) => entry.isDirectory() && /^[0-9]+(?:\.[0-9]+){3}$/.test(entry.name))
			.map((entry) => entry.name)
			.sort(compareNumericVersions)
			.reverse();
		for (const version of versions) {
			const directory = path.join(cacheRoot, version);
			const complete = DESKTOP_RUNTIME_EXECUTABLES.every((name) => {
				const executable = path.join(directory, name);
				return existsSync(executable) && statSync(executable).size > 0;
			});
			if (complete) return path.join(directory, 'codex.exe');
		}
	} catch {
		// A missing or unreadable cache simply falls through to registered-package discovery.
	}
	return null;
}

function candidateFromPackageLocation(packageLocation) {
	if (typeof packageLocation !== 'string' || !path.isAbsolute(packageLocation)) return null;
	const normalized = path.normalize(packageLocation);
	const match = /^OpenAI\.Codex_([0-9]+(?:\.[0-9]+){3})_x64__2p2nqsd0c76g0$/.exec(path.basename(normalized));
	if (match === null) return null;
	return { version: match[1], resources: path.join(normalized, 'app', 'resources') };
}

function discoverWindowsPackageLocations(environment, run) {
	try {
		const result = run('powershell.exe', [...WINDOWS_PACKAGE_LOCATION_ARGS], { ...WINDOWS_PACKAGE_LOCATION_OPTIONS, env: environment });
		if (result.error || result.status !== 0 || typeof result.stdout !== 'string') return [];
		const location = result.stdout.trim();
		return location.length === 0 ? [] : [location];
	} catch {
		return [];
	}
}

function inferredProgramFiles(environment) {
	const systemDrive = windowsEnvironmentValue(environment, 'SystemDrive');
	if (systemDrive !== null) {
		const root = path.isAbsolute(systemDrive) ? systemDrive : `${systemDrive}${path.sep}`;
		return path.join(root, 'Program Files');
	}
	const localAppData = windowsEnvironmentValue(environment, 'LOCALAPPDATA') ?? inferredLocalAppData(environment);
	return localAppData === null ? null : path.join(path.parse(localAppData).root, 'Program Files');
}

function inferredLocalAppData(environment) {
	const appData = windowsEnvironmentValue(environment, 'APPDATA');
	if (appData !== null) return path.join(path.dirname(appData), 'Local');
	const userProfile = windowsEnvironmentValue(environment, 'USERPROFILE');
	return userProfile === null ? null : path.join(userProfile, 'AppData', 'Local');
}

function candidateLocalAppDataRoots(environment) {
	const userProfile = windowsEnvironmentValue(environment, 'USERPROFILE');
	const appData = windowsEnvironmentValue(environment, 'APPDATA');
	const candidates = [
		userProfile === null ? null : path.join(userProfile, 'AppData', 'Local'),
		appData === null ? null : path.join(path.dirname(appData), 'Local'),
		windowsEnvironmentValue(environment, 'LOCALAPPDATA'),
	].filter((value) => value !== null);
	return [...new Set(candidates.map((value) => path.normalize(value)))];
}

function windowsEnvironmentValue(environment, name) {
	const match = Object.entries(environment).find(([key, value]) => key.toLowerCase() === name.toLowerCase()
		&& typeof value === 'string' && value.trim().length > 0);
	return match?.[1] ?? null;
}

function compareNumericVersions(left, right) {
	const leftParts = left.split('.').map(Number);
	const rightParts = right.split('.').map(Number);
	for (let index = 0; index < Math.max(leftParts.length, rightParts.length); index += 1) {
		const difference = (leftParts[index] ?? 0) - (rightParts[index] ?? 0);
		if (difference !== 0) return difference;
	}
	return 0;
}

export class CodexStdioTransport extends EventEmitter {
	#config;
	#spawn;
	#child = null;
	#decoder = null;
	#stderrTail = '';
	#requestId = 0;
	#pending = new Map();
	#timedOutRequestIds = new Set();
	#stopTimeoutMs;
	#usageMirror;
	#launchDependencies;
	#prepared = null;
	#preparations = new Set();

	constructor(config, dependencies = {}) {
		super();
		this.#config = config;
		this.#spawn = dependencies.spawn ?? spawn;
		this.#launchDependencies = dependencies.launch ?? {};
		this.#stopTimeoutMs = dependencies.stopTimeoutMs ?? DEFAULT_CHILD_STOP_TIMEOUT_MS;
		this.#usageMirror = dependencies.usageMirror === undefined ? defaultCodexUsageMirror() : dependencies.usageMirror;
	}

	setEnvironment(environment) {
		if (this.#child !== null) throw new CodexProtocolError('TRANSPORT_RUNNING', 'Codex environment cannot change after startup');
		if (environment === null || typeof environment !== 'object' || Array.isArray(environment)) throw new TypeError('Codex launch environment must be an object');
		this.#config = { ...this.#config, environment: { ...environment } };
	}

	setWorkingDirectory(cwd) {
		if (this.#child !== null) throw new CodexProtocolError('TRANSPORT_RUNNING', 'Codex workspace cannot change after startup');
		if (typeof cwd !== 'string' || cwd.trim() === '') throw new TypeError('Codex workspace must be a nonblank path');
		this.#config = { ...this.#config, cwd };
	}

	/**
	 * Resolves the launch ahead of start() without blocking the event loop, so start() keeps spawning synchronously and
	 * never reaches the spawnSync fallback. stop() aborts a lookup in flight and this rejects TRANSPORT_STOPPED.
	 */
	async prepareLaunch({ signal } = {}) {
		if (this.#child !== null) return;
		const config = this.#config;
		const controller = new AbortController();
		const abort = () => controller.abort();
		if (signal?.aborted) abort();
		else signal?.addEventListener?.('abort', abort, { once: true });
		this.#preparations.add(controller);
		try {
			let launch;
			try {
				launch = await resolveCodexLaunchAsync(config, { ...this.#launchDependencies, signal: controller.signal });
			} catch (error) {
				throw new CodexProtocolError('SPAWN_FAILED', `Could not start Codex app-server: ${sanitizeDiagnosticErrorMessage(error)}`, { cause: error });
			}
			if (controller.signal.aborted) throw new CodexProtocolError('TRANSPORT_STOPPED', 'Codex app-server transport stopped');
			this.#prepared = { config, launch };
		} finally {
			this.#preparations.delete(controller);
			signal?.removeEventListener?.('abort', abort);
		}
	}

	async start() {
		if (this.#child !== null) return;
		// A prepared launch is used once, and only for the configuration it was resolved for.
		const prepared = this.#prepared?.config === this.#config ? this.#prepared.launch : null;
		this.#prepared = null;
		return this.#spawnChild(prepared);
	}

	async #spawnChild(prepared) {
		this.#decoder = new JsonlDecoder({ maxBytes: APP_SERVER_MAX_LINE_BYTES });
		let child;
		try {
			const launch = prepared ?? resolveCodexLaunch(this.#config, this.#launchDependencies);
			child = this.#spawn(launch.command, launch.args, {
				cwd: this.#config.cwd,
				env: launch.environment,
				stdio: ['pipe', 'pipe', 'pipe'],
				windowsHide: true,
			});
		} catch (error) {
			throw new CodexProtocolError('SPAWN_FAILED', `Could not start Codex app-server: ${sanitizeDiagnosticErrorMessage(error)}`, { cause: error });
		}
		this.#child = child;
		child.stdout.on('data', (chunk) => this.#onStdout(child, chunk));
		this.#stderrTail = '';
		const reportDiagnostic = (line) => {
			try {
				const text = sanitizeDiagnosticText(line, { maxBytes: 4_096 });
				this.#stderrTail = (this.#stderrTail + text).slice(-1_024);
				this.emit('diagnostic', text);
			} catch { /* diagnostics cannot interrupt provider IO */ }
		};
		const environment = this.#config.environment ?? process.env;
		const usesApiKey = environmentValue(environment, 'OPENAI_API_KEY') !== null || environmentValue(environment, 'CODEX_API_KEY') !== null;
		const diagnostics = usesApiKey ? createCredentialLineRedactor(reportDiagnostic) : { write: reportDiagnostic, end() {} };
		child.stderr.on('data', (chunk) => diagnostics.write(chunk));
		child.stderr.on('end', () => diagnostics.end());
		child.on('exit', (code, signal) => this.#onExit(child, code, signal));
		await new Promise((resolve, reject) => {
			const onSpawn = () => { cleanup(); resolve(); };
			const onError = (error) => {
				cleanup();
				if (child === this.#child) this.#child = null;
				reject(new CodexProtocolError('SPAWN_FAILED', `Could not start Codex app-server: ${sanitizeDiagnosticErrorMessage(error)}`, { cause: error }));
			};
			const cleanup = () => { child.off('spawn', onSpawn); child.off('error', onError); };
			child.once('spawn', onSpawn);
			child.once('error', onError);
			if (Number.isInteger(child.pid) && child.pid > 0) onSpawn();
		});
		this.#ownRuntimeErrors(child);
	}

	request(method, params = {}, { timeoutMs = DEFAULT_REQUEST_TIMEOUT_MS, signal } = {}) {
		this.#requireRunning();
		if (signal?.aborted) return Promise.reject(new CodexProtocolError('REQUEST_ABORTED', `Codex request '${method}' was aborted`));
		const id = this.#nextRequestId();
		const response = new Promise((resolve, reject) => {
			const onAbort = () => {
				if (!this.#pending.delete(id)) return;
				clearTimeout(timer);
				this.#rememberTimedOutRequest(id);
				reject(new CodexProtocolError('REQUEST_ABORTED', `Codex request '${method}' was aborted`));
			};
			const timer = setTimeout(() => {
				this.#pending.delete(id);
				signal?.removeEventListener?.('abort', onAbort);
				this.#rememberTimedOutRequest(id);
				reject(new CodexProtocolError('REQUEST_TIMEOUT', `Codex request '${method}' timed out after ${timeoutMs} ms`));
			}, timeoutMs);
			this.#pending.set(id, { method, resolve, reject, timer, signal, onAbort });
			signal?.addEventListener?.('abort', onAbort, { once: true });
			if (signal?.aborted) {
				onAbort();
				return;
			}
			try {
				this.#write({ id, method, params });
			} catch (error) {
				clearTimeout(timer);
				this.#pending.delete(id);
				signal?.removeEventListener?.('abort', onAbort);
				reject(error);
			}
		});
		if (this.#usageMirror !== null) this.#mirrorRequest(method, params, response);
		return response;
	}

	// Ephemeral threads write no rollout, so the mirror records their usage; non-ephemeral threads Codex records itself.
	#mirrorRequest(method, params, response) {
		const mirror = this.#usageMirror;
		try {
			if (method === 'thread/start' && params?.ephemeral === true) {
				response.then((result) => {
					try {
						mirror.startThread({ threadId: result?.thread?.id, model: result?.model ?? params.model ?? this.#config.model,
							serviceTier: result?.serviceTier ?? params.serviceTier ?? this.#config.serviceTier });
					} catch { /* usage mirroring never affects the session */ }
				}, () => {});
			} else if (method === 'turn/start') mirror.turn({ threadId: params?.threadId, model: params?.model, serviceTier: params?.serviceTier });
			else if (method === 'thread/unsubscribe') mirror.endThread(params?.threadId);
		} catch { /* usage mirroring never affects the session */ }
	}

	notify(method, params = {}) {
		this.#requireRunning();
		this.#write({ method, params });
	}

	respond(id, result) {
		this.#requireRunning();
		if ((typeof id !== 'string' || id.length === 0) && !Number.isSafeInteger(id)) {
			throw new TypeError('Codex server request id must be a nonblank string or safe integer');
		}
		this.#write({ id, result });
	}

	async stop() {
		this.#prepared = null;
		for (const preparation of this.#preparations) preparation.abort();
		const child = this.#child;
		if (child === null) return;
		this.#child = null;
		this.#rejectPending(new CodexProtocolError('TRANSPORT_STOPPED', 'Codex app-server transport stopped'));
		await terminateChildProcess(child, { timeoutMs: this.#stopTimeoutMs });
	}

	#onStdout(child, chunk) {
		if (child !== this.#child) return;
		try {
			for (const message of this.#decoder.push(chunk)) this.#acceptMessage(message);
		} catch (error) {
			this.emit('protocolError', new CodexProtocolError(error.code ?? 'INVALID_RESPONSE', error.message, { cause: error }));
			void this.stop().catch((stopError) => this.emit('protocolError', stopError));
		}
	}

	#acceptMessage(message) {
		if (Object.hasOwn(message, 'id') && typeof message.method === 'string') {
			this.emit('serverRequest', { id: message.id, method: message.method, params: message.params ?? {} });
			return;
		}
		if (Object.hasOwn(message, 'id')) {
			const pending = this.#pending.get(message.id);
			if (pending === undefined) {
				if (this.#timedOutRequestIds.delete(message.id)) return;
				this.emit('protocolError', new CodexProtocolError('UNKNOWN_RESPONSE_ID', `Codex response used unknown id '${String(message.id)}'`));
				return;
			}
			this.#pending.delete(message.id);
			clearTimeout(pending.timer);
			pending.signal?.removeEventListener?.('abort', pending.onAbort);
			if (Object.hasOwn(message, 'error')) pending.reject(new CodexProtocolError('RPC_ERROR', `${pending.method}: ${rpcErrorMessage(message.error)}`));
			else if (Object.hasOwn(message, 'result')) pending.resolve(message.result);
			else pending.reject(new CodexProtocolError('INVALID_RESPONSE', `Codex response for '${pending.method}' has no result or error`));
			return;
		}
		if (typeof message.method === 'string' && !Object.hasOwn(message, 'id')) {
			if (message.method === 'thread/tokenUsage/updated' && this.#usageMirror !== null) {
				try {
					this.#usageMirror.usage({ threadId: message.params?.threadId, turnId: message.params?.turnId,
						last: message.params?.tokenUsage?.last, total: message.params?.tokenUsage?.total });
				} catch { /* usage mirroring never affects the session */ }
			}
			this.emit('notification', { method: message.method, params: message.params ?? {} });
			return;
		}
		this.emit('protocolError', new CodexProtocolError('INVALID_RESPONSE', 'Codex app-server emitted an invalid JSON-RPC message'));
	}

	#onExit(child, code, signal) {
		if (child !== this.#child) return;
		this.#child = null;
		// The stderr tail is the only record of a launch that fails before speaking the protocol.
		const stderr = this.#stderrTail.trim();
		const error = new CodexProtocolError('PROCESS_EXITED', `Codex app-server exited (code=${String(code)}, signal=${String(signal)})${stderr ? `: ${stderr}` : ''}`);
		this.#rejectPending(error);
		this.emit('exit', error);
	}

	#ownRuntimeErrors(child) {
		const own = (source) => source?.on?.('error', (error) => this.#onRuntimeError(child, error));
		own(child);
		own(child.stdin);
		own(child.stdout);
		own(child.stderr);
	}

	#onRuntimeError(child, cause) {
		if (child !== this.#child) return;
		this.#child = null;
		const error = new CodexProtocolError(
			'PROCESS_IO_ERROR',
			`Codex app-server process I/O failed: ${sanitizeDiagnosticErrorMessage(cause)}`,
			{ cause },
		);
		this.#rejectPending(error);
		this.emit('exit', error);
		void terminateChildProcess(child, { timeoutMs: this.#stopTimeoutMs })
			.catch((stopError) => {
				// The exit above already retired this child. Cleanup diagnostics must
				// remain visible without reporting a failure of a healthy successor.
				try { this.emit('diagnostic', `Retired Codex process cleanup failed: ${sanitizeDiagnosticErrorMessage(stopError)}`); } catch { /* diagnostics cannot interrupt provider IO */ }
			});
	}

	#write(message) {
		this.#requireRunning();
		this.#child.stdin.write(encodeJsonLine(message, { maxBytes: APP_SERVER_MAX_LINE_BYTES }));
	}

	#requireRunning() {
		if (this.#child === null || this.#child.killed) throw new CodexProtocolError('TRANSPORT_NOT_RUNNING', 'Codex app-server transport is not running');
	}

	#nextRequestId() {
		if (this.#requestId === Number.MAX_SAFE_INTEGER) throw new CodexProtocolError('REQUEST_ID_EXHAUSTED', 'Codex request ID sequence is exhausted');
		this.#requestId += 1;
		return this.#requestId;
	}

	#rememberTimedOutRequest(id) {
		this.#timedOutRequestIds.add(id);
		if (this.#timedOutRequestIds.size <= MAX_TIMED_OUT_REQUEST_IDS) return;
		this.#timedOutRequestIds.delete(this.#timedOutRequestIds.values().next().value);
	}

	#rejectPending(error) {
		for (const pending of this.#pending.values()) {
			clearTimeout(pending.timer);
			pending.signal?.removeEventListener?.('abort', pending.onAbort);
			pending.reject(error);
		}
		this.#pending.clear();
	}
}

export async function listCodexModels(transport, {
	signal,
	maxPages = 32,
	maxModels = 512,
	yieldControl = () => new Promise((resolve) => setImmediate(resolve)),
} = {}) {
	const models = [];
	const seenCursors = new Set();
	let cursor = null;
	for (let page = 0; page < maxPages; page += 1) {
		throwIfCatalogAborted(signal);
		const response = await transport.request(
			'model/list',
			{ cursor, limit: 100, includeHidden: false },
			{ signal },
		);
		throwIfCatalogAborted(signal);
		if (!Array.isArray(response?.data)) throw new CodexProtocolError('INVALID_CATALOG', 'model/list response must contain a data array');
		if (models.length + response.data.length > maxModels) {
			throw new CodexProtocolError('CATALOG_MODEL_LIMIT', `Codex model catalog exceeds ${maxModels} entries`);
		}
		models.push(...response.data);
		const nextCursor = response.nextCursor ?? null;
		if (nextCursor === null) return models;
		if (typeof nextCursor !== 'string' || nextCursor.trim().length === 0 || nextCursor.length > 1_024) {
			throw new CodexProtocolError('INVALID_CATALOG_CURSOR', 'model/list nextCursor must be a bounded nonblank string or null');
		}
		if (seenCursors.has(nextCursor)) throw new CodexProtocolError('CATALOG_CURSOR_LOOP', 'model/list repeated a pagination cursor');
		seenCursors.add(nextCursor);
		cursor = nextCursor;
		if (page + 1 >= maxPages) throw new CodexProtocolError('CATALOG_PAGE_LIMIT', `Codex model catalog exceeds ${maxPages} pages`);
		await yieldControl();
	}
	throw new CodexProtocolError('CATALOG_PAGE_LIMIT', `Codex model catalog exceeds ${maxPages} pages`);
}

function throwIfCatalogAborted(signal) {
	if (signal?.aborted) throw new CodexProtocolError('REQUEST_ABORTED', 'Codex model catalog refresh was aborted');
}

function profileValue(value, field) {
	if (typeof value !== 'string' || !PROFILE_VALUE_PATTERN.test(value)) throw new TypeError(`${field} contains an unsupported profile value`);
	return value;
}

function rpcErrorMessage(error) {
	if (error && typeof error.message === 'string') return redact(error.message);
	return 'unknown JSON-RPC error';
}

function redact(value) {
	return sanitizeDiagnosticText(value, { maxBytes: 4_096 });
}
