import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import { createServer } from "node:http";
import { after, before, beforeEach, describe, test } from "node:test";
import { fileURLToPath } from "node:url";

// The two activation routes over HTTP. server.mjs runs as a child process whose upstream is a stub
// server in this process, which records each request and issues a code for any challenge.
const serverPath = fileURLToPath(new URL("../server.mjs", import.meta.url));
const challengePath = "/api/v2/device/taptopay/activate/challenge";
const issued = { isSuccess: true, responseData: { code: "012345", expiresAt: "later", alreadyIssued: false } };

let upstream;
let upstreamRequests = [];
let child;
let baseUrl;

/** @returns {Promise<number>} A port nothing listened on a moment ago. */
async function freePort() {
  const probe = createServer();
  probe.listen(0, "127.0.0.1");
  await once(probe, "listening");
  const { port } = probe.address();
  probe.close();
  await once(probe, "close");
  return port;
}

/**
 * Waits for the server's listening line, for at most ten seconds.
 * @param {import("node:child_process").ChildProcess} server The running server.
 * @returns {Promise<void>} Settles once the line is printed.
 * @throws {Error} When the server exits or stays silent, with what it printed.
 */
function listening(server) {
  return new Promise((resolve, reject) => {
    let output = "";
    const timer = setTimeout(() => reject(new Error(`The server did not start: ${output}`)), 10_000);
    server.stdout.on("data", (chunk) => {
      output += chunk;
      if (output.includes("listening on")) {
        clearTimeout(timer);
        resolve();
      }
    });
    server.stderr.on("data", (chunk) => {
      output += chunk;
    });
    server.once("exit", (code) => {
      clearTimeout(timer);
      reject(new Error(`The server exited with ${code}: ${output}`));
    });
  });
}

/**
 * @param {string} path The route.
 * @param {object | string} body The request body; a string is sent as it is.
 * @returns {Promise<{status: number, text: string}>} What the server answered.
 */
async function post(path, body) {
  const response = await fetch(baseUrl + path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: typeof body === "string" ? body : JSON.stringify(body)
  });
  return { status: response.status, text: await response.text() };
}

before(async () => {
  upstream = createServer((req, res) => {
    let body = "";
    req.on("data", (chunk) => {
      body += chunk;
    });
    req.on("end", () => {
      upstreamRequests.push({ path: req.url, body: body ? JSON.parse(body) : null });
      if (req.url === challengePath) {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify(issued));
      } else {
        res.writeHead(404, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ isSuccess: false }));
      }
    });
  });
  upstream.listen(0, "127.0.0.1");
  await once(upstream, "listening");

  const port = await freePort();
  baseUrl = `http://127.0.0.1:${port}`;
  child = spawn(process.execPath, [serverPath], {
    env: {
      PAYABLI_ENV_FILE: "/dev/null",
      PORT: String(port),
      PAYABLI_API_BASE_URL: `http://127.0.0.1:${upstream.address().port}/api`,
      PAYABLI_ALLOWED_API_HOSTS: "127.0.0.1",
      PAYABLI_ALLOW_INSECURE_UPSTREAM: "true",
      PAYABLI_ACCESS_TOKEN: "test-token"
    },
    stdio: ["ignore", "pipe", "pipe"]
  });
  await listening(child);
});

after(async () => {
  child?.kill();
  upstream?.close();
});

beforeEach(() => {
  upstreamRequests = [];
});

describe("POST /payabli/activation-id", () => {
  test("answers 204 with no body, and a code request with no deviceId is then for the reported device", async () => {
    const report = await post("/payabli/activation-id", { entry: "entry-a", deviceId: "reported-device" });
    assert.equal(report.status, 204);
    assert.equal(report.text, "");

    const answer = await post("/payabli/activation-code", { entry: "entry-a" });
    assert.equal(answer.status, 200);
    assert.equal(JSON.parse(answer.text).resolvedFrom, "reported");
    assert.deepEqual(
      upstreamRequests.map((request) => request.path),
      [challengePath],
      "the reported device is challenged and no device list is read"
    );
    assert.equal(upstreamRequests[0].body.deviceId, "reported-device");
  });

  test("refuses a body that is not a JSON object with 400", async () => {
    const report = await post("/payabli/activation-id", "[]");
    assert.equal(report.status, 400);
  });

  test("refuses a report with no deviceId with 400", async () => {
    const report = await post("/payabli/activation-id", { entry: "entry-b" });
    assert.equal(report.status, 400);
    assert.match(JSON.parse(report.text).detail, /deviceId/);
  });
});
