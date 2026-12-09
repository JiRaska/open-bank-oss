// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
const { join } = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const source = readFileSync(join(__dirname, "mcp-customer.js"), "utf8")
  .replace(/^import .*$/gm, "")
  .replace("export const options", "const options")
  .replace(/export function /g, "function ");

function response(status, rawBody, duration) {
  return {
    status,
    timings: { duration },
    json: () => JSON.parse(rawBody),
  };
}

function toolError(message, duration = 42) {
  return response(200, JSON.stringify({
    result: { isError: true, content: [{ type: "text", text: message }] },
  }), duration);
}

function runToolMix(res) {
  const metrics = new Map();
  class Metric {
    constructor(name) {
      this.samples = [];
      metrics.set(name, this);
    }

    add(value, tags) {
      this.samples.push({ value, tags });
    }
  }
  const math = Object.create(Math);
  math.random = () => 0; // list_accounts, the first weighted read tool
  const http = {
    expectedStatuses: () => ({}),
    setResponseCallback: () => {},
    post: () => res,
    get: () => {
      throw new Error("toolMix must not scrape metrics");
    },
  };
  const check = (value, checks) => Object.values(checks).map((predicate) => predicate(value)).every(Boolean);
  const fail = (message) => {
    throw new Error(message);
  };
  const context = vm.createContext({
    __ENV: {
      MCP_PERF_URL: "http://localhost:8150/mcp",
      MCP_PERF_AGENT_TOKEN: "synthetic-test-token",
      MCP_PERF_ACCOUNT_ID: "00000000-0000-4000-8000-000000000001",
    },
    console,
    Math: math,
    http,
    check,
    fail,
    Counter: Metric,
    Rate: Metric,
    Trend: Metric,
  });
  vm.runInContext(
    `${source}\nglobalThis.toolMixForTest = toolMix;`,
    context,
    { filename: "mcp-customer.js" },
  );
  context.toolMixForTest();
  return (name) => metrics.get(name).samples.map((sample) => sample.value);
}

test("a non-200 read response emits duration and unavailable SLO samples", () => {
  const samples = runToolMix(response(503, JSON.stringify({ error: { message: "down" } }), 51));
  assert.deepEqual(samples("mcp_read_tool_duration"), [51]);
  assert.deepEqual(samples("mcp_read_tool_unavailable"), [true]);
});

test("an invalid-JSON read response emits duration and unavailable SLO samples", () => {
  const samples = runToolMix(response(200, "not JSON", 52));
  assert.deepEqual(samples("mcp_read_tool_duration"), [52]);
  assert.deepEqual(samples("mcp_read_tool_unavailable"), [true]);
});

test("availability distinguishes a policy DENY from production UNAVAILABLE", () => {
  const deny = runToolMix(toolError("Denied by policy: no matching allow rule", 53));
  assert.deepEqual(deny("mcp_read_tool_duration"), [53]);
  assert.deepEqual(deny("mcp_read_tool_unavailable"), [false]);

  const unavailable = runToolMix(toolError("Authorization unavailable", 54));
  assert.deepEqual(unavailable("mcp_read_tool_duration"), [54]);
  assert.deepEqual(unavailable("mcp_read_tool_unavailable"), [true]);
});
