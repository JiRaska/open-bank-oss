---
id: market-analyst
plane: control
adr: ADR-0380
---

# market-analyst

## Mission

Answers an operator's questions about EU market admission. It reads the passport grants the product
catalog holds and asks the catalog to SIMULATE whether an offering would be admitted in a host
country, through three read-only MCP tools in openbank-mcp-service. It explains the answer; it
changes nothing.

## Why this agent exists

Working out why an offering is or is not admitted in a host country means reading several grants,
the country pack in force and the admission checks together. The simulation endpoint already
evaluates that question without side effects, so an agent can do the reading and the explaining
while the decision stays with people.

## Human oversight

The agent has no write path at all. There is no approve, activate or revoke tool in the MCP surface,
those names are hard-denied for every agent in `agents.yaml`, and the charter's own deny list also
covers every proposal and write tool. A change to a passport grant is taken by a human on the
catalog's own path. `MarketAnalystCharterTest` evaluates the real OPA policy against this charter.

## Known gaps

- No agent loop authenticates as this id yet; an operator's MCP client drives the tools.
- The MCP service's machine identity still needs a catalog read grant before the downstream calls
  succeed in a deployed environment.
