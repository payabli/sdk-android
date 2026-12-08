import assert from "node:assert/strict";
import { afterEach, beforeEach, describe, test } from "node:test";

import { forgetReportedActivationIds, reportActivationId } from "../lib/activation-ids.mjs";
import { requestActivationCode } from "../lib/card-present.mjs";
import { LocalTokenServerError, publicErrorMessage, redactSensitiveText } from "../lib/errors.mjs";

// The upstream is a stub of fetch that records each path it is asked for. answerEveryRequestWith
// answers every one with the same envelope; answerByPath answers each by its path and records the
// body. accessToken is passed in, so no credential exchange runs.
const realFetch = globalThis.fetch;
let requestedPaths = [];
let requestedBodies = [];

function answerEveryRequestWith(envelope) {
  globalThis.fetch = async (url) => {
    requestedPaths.push(new URL(url).pathname);
    return new Response(JSON.stringify(envelope), { status: 200 });
  };
}

/**
 * Answers each request with the first route whose pattern matches its path.
 * @param {Array<{path: RegExp, status?: number, envelope: object}>} routes
 * @throws {Error} For a path no route matches, so an unexpected request fails the test.
 */
function answerByPath(routes) {
  globalThis.fetch = async (url, init = {}) => {
    const path = new URL(url).pathname;
    requestedPaths.push(path);
    requestedBodies.push(init.body ? JSON.parse(init.body) : null);
    const route = routes.find((candidate) => candidate.path.test(path));
    if (!route) {
      throw new Error(`No stubbed answer for ${path}`);
    }
    return new Response(JSON.stringify(route.envelope), { status: route.status ?? 200 });
  };
}

function resetUpstream() {
  forgetReportedActivationIds();
  requestedPaths = [];
  requestedBodies = [];
}

const declined = { isSuccess: false, responseData: { resultCode: 400, resultText: "Device is not pending" } };
const issued = { isSuccess: true, responseData: { code: "012345", expiresAt: "later", alreadyIssued: false } };
const options = { entry: "entry-a", deviceId: "", accessToken: "test-token" };

const challengePath = /\/v2\/device\/taptopay\/activate\/challenge$/;

// entry-a lists one device, and that device is a pending SoftPOS one (deviceStatus 2).
const onePendingDevice = [
  {
    path: /\/Cloud\/list\/entry-a$/,
    envelope: { isSuccess: true, responseList: [{ deviceId: "only-pending" }] }
  },
  {
    path: /\/Device\/get\/entry-a\/only-pending$/,
    envelope: {
      isSuccess: true,
      responseData: {
        deviceId: "only-pending",
        deviceType: "SoftPOS",
        deviceStatus: 2,
        createdAt: "2026-12-01T00:00:00Z"
      }
    }
  },
  { path: challengePath, envelope: issued }
];

describe("requestActivationCode with a reported activation ID", () => {
  beforeEach(() => {
    forgetReportedActivationIds();
    requestedPaths = [];
  });
  afterEach(() => {
    globalThis.fetch = realFetch;
  });

  test("asks for the reported device's challenge and lists no devices", async () => {
    reportActivationId("entry-a", "reported-id");
    answerEveryRequestWith(issued);

    const answer = await requestActivationCode(options);

    assert.equal(answer.deviceId, "reported-id");
    assert.equal(answer.resolvedFrom, "reported");
    assert.equal(requestedPaths.length, 1);
    assert.match(requestedPaths[0], /\/v2\/device\/taptopay\/activate\/challenge$/);
  });

  test("a declined challenge names the device and how it was chosen, and falls back to no other", async () => {
    reportActivationId("entry-a", "stale-id");
    answerEveryRequestWith(declined);

    await assert.rejects(requestActivationCode(options), (error) => {
      assert.ok(error instanceof LocalTokenServerError);
      assert.equal(error.statusCode, 400);
      assert.match(error.message, /stale-id/);
      assert.match(error.message, /resolvedFrom reported/);
      return true;
    });
    assert.equal(requestedPaths.length, 1);
    assert.match(requestedPaths[0], /\/activate\/challenge$/);
  });

  test("a requested device's declined challenge names it as requested", async () => {
    reportActivationId("entry-a", "reported-id");
    answerEveryRequestWith(declined);

    await assert.rejects(
      requestActivationCode({ ...options, deviceId: "requested-id" }),
      /requested-id \(resolvedFrom request\)/
    );
    assert.equal(requestedPaths.length, 1);
  });
});

describe("requestActivationCode with no reported activation ID for the entry point", () => {
  beforeEach(resetUpstream);
  afterEach(() => {
    globalThis.fetch = realFetch;
  });

  test("with nothing reported, lists the devices and asks for the only pending one's challenge", async () => {
    answerByPath(onePendingDevice);

    const answer = await requestActivationCode(options);

    assert.equal(answer.deviceId, "only-pending");
    assert.equal(answer.resolvedFrom, "onlyPendingDevice");
    assert.equal(answer.code, "012345");
    assert.match(requestedPaths[0], /\/Cloud\/list\/entry-a$/);
    assert.match(requestedPaths.at(-1), challengePath);
    assert.deepEqual(requestedBodies.at(-1), { entry: "entry-a", deviceId: "only-pending" });
  });

  test("a report for another entry point is not used, and the device list is read the same way", async () => {
    reportActivationId("entry-b", "other-entry-id");
    answerByPath(onePendingDevice);

    const answer = await requestActivationCode(options);

    assert.equal(answer.deviceId, "only-pending");
    assert.equal(answer.resolvedFrom, "onlyPendingDevice");
    assert.match(requestedPaths[0], /\/Cloud\/list\/entry-a$/);
    assert.match(requestedPaths.at(-1), challengePath);
    assert.deepEqual(requestedBodies.at(-1), { entry: "entry-a", deviceId: "only-pending" });
  });
});

describe("an activation code in a failed challenge", () => {
  beforeEach(resetUpstream);
  afterEach(() => {
    globalThis.fetch = realFetch;
  });

  test("is in neither the error message, the response detail nor the logged stack", async () => {
    answerByPath([{ path: challengePath, status: 500, envelope: { responseData: { code: "012345" } } }]);

    await assert.rejects(requestActivationCode({ ...options, deviceId: "requested-id" }), (error) => {
      assert.ok(error instanceof LocalTokenServerError);
      assert.equal(error.statusCode, 502);
      assert.match(error.message, /HTTP 500/);
      assert.doesNotMatch(error.message, /012345/);
      // server.mjs answers with publicErrorMessage(error) and logs redactSensitiveText(error.stack).
      assert.doesNotMatch(publicErrorMessage(error), /012345/);
      assert.doesNotMatch(redactSensitiveText(error.stack), /012345/);
      return true;
    });
    assert.equal(requestedPaths.length, 1);
  });

  for (const [shape, body, code] of [
    ["a number", JSON.stringify({ responseData: { code: 654321 } }), "654321"],
    ["text that is not JSON", '{"responseData":{"code":"012345"', "012345"],
    ["text cut off inside the code", '{"responseData":{"activationCode":"0123', "0123"]
  ]) {
    test(`given as ${shape} is in neither the response detail nor the logged stack`, async () => {
      globalThis.fetch = async (url) => {
        requestedPaths.push(new URL(url).pathname);
        return new Response(body, { status: 500 });
      };

      await assert.rejects(requestActivationCode({ ...options, deviceId: "requested-id" }), (error) => {
        assert.ok(error instanceof LocalTokenServerError);
        assert.doesNotMatch(publicErrorMessage(error), new RegExp(code));
        assert.doesNotMatch(redactSensitiveText(error.stack), new RegExp(code));
        return true;
      });
    });
  }
});
