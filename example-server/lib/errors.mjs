// The error type the routes throw, and the two functions that decide what a client is told.
//
// Kept apart from everything else because every other module throws these and none of them should
// have to know how a message reaches a response.

// Keys whose values never reach a response or a log, compared in lower case.
const secretKeys = new Set([
  "access_token",
  "accesstoken",
  "token",
  "clientsecret",
  "client_secret",
  "secret",
  "code",
  "activationcode"
]);

// Six digits with no letter or digit on either side: an activation code, wherever it appears.
const sixDigitRun = /(?<![0-9a-z])\d{6}(?![0-9a-z])/gi;

export class LocalTokenServerError extends Error {
  constructor(statusCode, message) {
    super(message);
    this.statusCode = statusCode;
  }
}

export function publicErrorMessage(error) {
  return redactSensitiveText(error instanceof Error ? error.message : String(error));
}

export function redactSensitiveText(value) {
  return value
    .replace(/(bearer\s+)[a-z0-9._~+/-]+=*/gi, "$1[REDACTED]")
    .replace(
      /("(?:access_token|accessToken|token|clientSecret|client_secret|secret)"\s*:\s*)"[^"]*"/gi,
      '$1"[REDACTED]"'
    )
    .replace(
      /((?:access_token|accessToken|token|clientSecret|client_secret|secret)=)[^\s&]+/gi,
      "$1[REDACTED]"
    )
    .replace(sixDigitRun, "[REDACTED]");
}

/**
 * Describes an upstream answer for an error message, with no secret in it.
 *
 * @param {string} text the answer's body as received.
 * @returns {string} a JSON body with each secret key's value replaced at any depth, or, for a body that is not
 *   JSON, its size alone, since a code in free text has no shape a pattern can find.
 */
export function describeUpstreamBody(text) {
  if (!text) {
    return "an empty body";
  }
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    return `a body that is not JSON (${Buffer.byteLength(text)} bytes)`;
  }
  return redactSensitiveText(JSON.stringify(withoutSecrets(parsed)));
}

function withoutSecrets(value) {
  if (Array.isArray(value)) {
    return value.map(withoutSecrets);
  }
  if (value && typeof value === "object") {
    return Object.fromEntries(
      Object.entries(value).map(([key, item]) => [
        key,
        secretKeys.has(key.toLowerCase()) ? "[REDACTED]" : withoutSecrets(item)
      ])
    );
  }
  // Before JSON.stringify writes a line break as \n, which would put a letter against the digits.
  if (typeof value === "string") {
    return value.replace(sixDigitRun, "[REDACTED]");
  }
  return value;
}
