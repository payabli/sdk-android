import assert from "node:assert/strict";
import { afterEach, describe, test } from "node:test";

import { publicErrorMessage, redactSensitiveText } from "../lib/errors.mjs";
import { exchangeCredentials } from "../lib/tokens.mjs";

const realFetch = globalThis.fetch;
const options = { clientId: "test-client", clientSecret: "test-secret" };

describe("a refused token exchange", () => {
  afterEach(() => {
    globalThis.fetch = realFetch;
  });

  test("reports a body that is not JSON by its size, so a token in it is not repeated", async () => {
    globalThis.fetch = async () => new Response("access_token: tok-0001\n", { status: 401 });

    await assert.rejects(exchangeCredentials(options, { forceRefresh: true }), (error) => {
      assert.match(publicErrorMessage(error), /HTTP 401: a body that is not JSON \(23 bytes\)/);
      assert.doesNotMatch(redactSensitiveText(error.stack), /tok-0001/);
      return true;
    });
  });

  test("reports a JSON body with each credential's value replaced", async () => {
    globalThis.fetch = async () =>
      new Response(JSON.stringify({ error: "invalid_client", detail: { access_token: { value: "tok-0002" } } }), {
        status: 401
      });

    await assert.rejects(exchangeCredentials(options, { forceRefresh: true }), (error) => {
      assert.match(publicErrorMessage(error), /invalid_client/);
      assert.doesNotMatch(redactSensitiveText(error.stack), /tok-0002/);
      return true;
    });
  });
});
