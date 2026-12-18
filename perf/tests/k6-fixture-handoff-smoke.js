// SPDX-License-Identifier: Apache-2.0
// Runtime contract probe only: synthetic IDs to an ephemeral loopback consumer, no bank calls.
import http from "k6/http";
import { buildFixtureManifest, handoffFixtureManifest } from "../k6/fixture-handoff.mjs";

export default function () {
  const manifest = buildFixtureManifest(["synthetic-independent-1", "synthetic-independent-2"], ["synthetic-contention-1", "synthetic-contention-2"], "CZK", "1000000.00");
  handoffFixtureManifest((url, body, params) => http.post(url, body, params), __ENV.FIXTURE_HANDOFF_URL, manifest);
}
