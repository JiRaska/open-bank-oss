// SPDX-License-Identifier: Apache-2.0
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import test from "node:test";
import { buildFixtureManifest, fixtureHandoffRequest, handoffFixtureManifest, parsePreparedFixtureManifest, validateFixtureOrigin, validateFixturePoolSizes } from "../k6/fixture-handoff.mjs";

const PREPARED_INDEPENDENT = [
  "22222222-2222-4222-8222-222222222221",
  "22222222-2222-4222-8222-222222222222",
];
const PREPARED_CONTENTION = [
  "22222222-2222-4222-8222-222222222223",
  "22222222-2222-4222-8222-222222222224",
];

test("k6 setup handoff reaches a loopback consumer with synthetic IDs and no credentials", async (t) => {
  let received;
  const server = createServer((request, response) => {
    assert.equal(request.method, "POST");
    assert.equal(request.url, "/v1/k6-fixtures");
    assert.equal(request.headers["content-type"], "application/json");
    assert.equal(request.headers.authorization, undefined);
    let body = "";
    request.setEncoding("utf8");
    request.on("data", (part) => { body += part; });
    request.on("end", () => {
      received = JSON.parse(body);
      const expected = ["schema_version", "source", "currency", "funding_amount", "independent_account_ids", "contention_account_ids"];
      if (Object.keys(received).sort().join(",") !== expected.sort().join(",") || received.schema_version !== 1) {
        response.writeHead(400).end();
        return;
      }
      response.writeHead(201).end();
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => server.close());

  const origin = `http://127.0.0.1:${server.address().port}`;
  const manifest = buildFixtureManifest(["synthetic-independent-1", "synthetic-independent-2"], ["synthetic-contention-1", "synthetic-contention-2"], "CZK", "1000000.00");
  const request = fixtureHandoffRequest(origin, manifest);
  assert.equal(request.url, `${origin}/v1/k6-fixtures`);
  assert.deepEqual(request.params.headers, { "Content-Type": "application/json" });
  assert.equal(request.params.redirects, 0);

  const response = await fetch(request.url, {
    method: "POST",
    body: request.body,
    headers: request.params.headers,
    redirect: "manual",
    signal: AbortSignal.timeout(5000),
  });
  assert.equal(response.status, 201);
  assert.deepEqual(received, manifest);
  assert.equal(JSON.stringify(received).includes("token"), false);
  assert.equal(JSON.stringify(received).includes("secret"), false);

  let posted = false;
  assert.throws(() => handoffFixtureManifest(() => {
    posted = true;
    return { status: 201 };
  }, "http://example.test", manifest), /loopback/);
  assert.equal(posted, false);
});

test("contract builder and consumer reject unsafe or malformed fixture sets", () => {
  assert.throws(() => buildFixtureManifest([], [], "CZK", "1000000.00"), /1-23/);
  assert.throws(() => buildFixtureManifest(["one"], ["two", "three"], "CZK", "1000000.00"), /1-23/);
  assert.throws(() => buildFixtureManifest(Array.from({ length: 22 }, (_, i) => `acct-${i}`), ["last", "extra"], "CZK", "1000000.00"), /1-23/);
  assert.throws(() => validateFixturePoolSizes(20, 4), /1-23/);
  assert.throws(() => validateFixturePoolSizes(1, 3), /1-23/);
  assert.throws(() => validateFixturePoolSizes(0, 0), /1-23/);
  const manifest = buildFixtureManifest(["acct-1", "acct-2"], ["acct-3", "acct-4"], "CZK", "1000000.00");
  assert.throws(() => buildFixtureManifest(["same-id", "other"], ["same-id", "another"], "CZK", "1000000.00"), /unique/);
  assert.throws(() => buildFixtureManifest(["acct-1", "acct-2"], ["acct-3", "acct-4"], "CZK", "not-the-funded-value"), /currency or funding/);
  assert.throws(() => validateFixtureOrigin("http://127.0.0.1:8080\n"), /loopback/);
  assert.throws(() => fixtureHandoffRequest("http://127.0.0.1:8080/path", manifest), /loopback/);
  assert.throws(() => fixtureHandoffRequest("https://127.0.0.1:8080", manifest), /loopback/);
  assert.throws(() => fixtureHandoffRequest("http://user:pass@127.0.0.1:8080", manifest), /loopback/);
  assert.throws(() => fixtureHandoffRequest("http://127.0.0.1:8080", { ...manifest, access_token: "must-not-ship" }), /schema/);
});

test("prepared manifest mode accepts only exact bounded pre-funded account pools", () => {
  const manifest = buildFixtureManifest(PREPARED_INDEPENDENT, PREPARED_CONTENTION, "CZK", "1000000.00");
  assert.deepEqual(parsePreparedFixtureManifest(manifest, 2, 2), manifest);
  assert.throws(() => parsePreparedFixtureManifest(manifest, 3, 2), /configured bounded sizes/);
  assert.throws(() => parsePreparedFixtureManifest({ ...manifest, extra: "unexpected" }, 2, 2), /schema version/);
  assert.throws(() => parsePreparedFixtureManifest({ ...manifest, source: "untrusted" }, 2, 2), /schema version/);
  assert.throws(() => parsePreparedFixtureManifest({ ...manifest, funding_amount: "0.01" }, 2, 2), /funding metadata/);
  assert.throws(() => parsePreparedFixtureManifest({
    ...manifest,
    contention_account_ids: [PREPARED_INDEPENDENT[0], PREPARED_CONTENTION[1]],
  }, 2, 2), /unique across both pools/);
  assert.throws(() => parsePreparedFixtureManifest({
    ...manifest,
    independent_account_ids: ["not-a-uuid", PREPARED_INDEPENDENT[1]],
  }, 2, 2), /canonical UUIDs/);
});
