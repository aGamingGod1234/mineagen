// Retain old values too: late output from a retiring CLI must remain redacted. Each secret maps to its JSON-escaped
// form when that differs, because structured diagnostics sometimes embed an already escaped string.
const CREDENTIAL_ENV_NAME = /(?:API_KEY|TOKEN|SECRET|PASSWORD)$/i;
const credentials = new Map();
let credentialPairs = [];
let minCredentialLength = Infinity;
let combinedCredentialRegex = null;

function escapeRegExp(value) {
	return value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export function rememberCredential(value) {
	if (typeof value !== 'string' || value.length < 8 || credentials.has(value)) return;
	const escaped = JSON.stringify(value).slice(1, -1);
	const escapedForm = escaped === value ? null : escaped;
	credentials.set(value, escapedForm);
	credentialPairs.push([value, escapedForm]);
	if (value.length < minCredentialLength) minCredentialLength = value.length;
	if (escapedForm !== null && escapedForm.length < minCredentialLength) minCredentialLength = escapedForm.length;
	combinedCredentialRegex = null;
}

/** Remembers every credential-named environment variable. Enumerating process.env is the expensive part of redaction. */
export function rememberEnvironmentCredentials() {
	for (const name of Object.keys(process.env)) {
		if (CREDENTIAL_ENV_NAME.test(name)) rememberCredential(process.env[name]);
	}
}

export function redactCredentialText(value) {
	rememberEnvironmentCredentials();
	return redactRememberedCredentials(value);
}

/**
 * Redacts the credentials already remembered, without rescanning the environment. For a caller that scanned it once
 * for a whole structured value: scanning per string cost 0.3 s for each 60 KB observation in the protocol audit.
 */
export function redactRememberedCredentials(value) {
	let text = String(value ?? '');
	const count = credentialPairs.length;
	if (count === 0 || text.length < minCredentialLength) return text;
	if (count > 3) {
		if (combinedCredentialRegex === null) {
			const parts = [];
			for (let i = 0; i < count; i += 1) {
				const [secret, escaped] = credentialPairs[i];
				parts.push(escapeRegExp(secret));
				if (escaped !== null) parts.push(escapeRegExp(escaped));
			}
			combinedCredentialRegex = new RegExp(parts.join('|'));
		}
		if (!combinedCredentialRegex.test(text)) return text;
	}
	for (let i = 0; i < count; i += 1) {
		const [secret, escaped] = credentialPairs[i];
		if (text.includes(secret)) text = text.split(secret).join('[REDACTED]');
		if (escaped !== null && text.includes(escaped)) text = text.split(escaped).join('[REDACTED]');
	}
	return text;
}

/** Hold incomplete lines so a key split across stderr chunks cannot escape as separately logged fragments. */
export function createCredentialLineRedactor(emit) {
	let pending = '';
	let dropping = false;
	const flushLine = (line) => emit(dropping ? '[oversized diagnostic line omitted]' : redactCredentialText(line));
	return {
		write(chunk) {
			pending += String(chunk);
			for (let newline = pending.indexOf('\n'); newline >= 0; newline = pending.indexOf('\n')) {
				flushLine(pending.slice(0, newline));
				pending = pending.slice(newline + 1);
				dropping = false;
			}
			if (pending.length > 16_384) { pending = ''; dropping = true; }
		},
		end() { if (pending.length > 0 || dropping) flushLine(pending); pending = ''; dropping = false; },
	};
}
