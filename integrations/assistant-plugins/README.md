# Assistant platform packages for the customer MCP channel

These packages describe the OpenBank customer MCP channel for ChatGPT and Claude. Customers
connect through their assistant and select the accounts they want to share in OpenBank.
Issue #16614 tracks directory publication. The decision records linked in `listing.json`
cover customer access (ADR-0383), operational evidence (ADR-0384) and client admission (ADR-0385).

> **Shared package version 0.1.2.** The [customer MCP endpoint](https://mcp.open-bank.tech/customer/mcp)
> and its [RFC 9728 discovery document](https://mcp.open-bank.tech/.well-known/oauth-protected-resource/customer/mcp)
> are live. Publishing the packages still requires the owner-supplied values and evidence for the
> release checks in `listing.json`. The listing descriptions describe the target capabilities.

This directory is **not a released component**. It has no `version.txt` and is not registered with
release-please. `packageVersion` in `listing.json` is the package's own version for the vendor
listings.

## Layout

```
listing.json                 SINGLE SOURCE: name, logo, MCP profiles, scopes, admission, tools
assets/icon.svg, icon.png    the admin-ui brand mark (Sidebar.tsx), rendered at 512 px; no new brand
scripts/generate.py          renders packages/ from listing.json (packages/ is never hand-edited)
scripts/check.py             tool drift + structure + credential checks; --release; --selftest
packages/
  openai-plugin/             ZIP this folder for "Upload plugin archive" (ChatGPT + Codex)
    plugin.json, mcp.json            Agent Plugins format (root manifest + MCP config)
    .codex-plugin/plugin.json, .mcp.json   Codex compatibility manifest
    assets/icon.png, logo.png, logo.svg
  claude-code-plugin/        Claude Code plugin (.claude-plugin/plugin.json + .mcp.json)
  .claude-plugin/marketplace.json   marketplace that lists the Claude Code plugin
  claude-connector-listing/  answers for the Claude Connectors Directory portal form (not a file upload)
```

The package names, icons and MCP profiles come from `listing.json`. The bank assigns the
identity shown on its consent screen. The customers realm is generated from the
[bank's client allowlist](../../openbank-mcp-service/src/main/resources/mcp-client-allowlist.yaml).
The realm parity check validates those registrations. The package check validates the listing assets.

## Validate

```
python3 integrations/assistant-plugins/scripts/generate.py --check   # packages/ == listing.json render
python3 integrations/assistant-plugins/scripts/check.py              # drift + structure, exit 1 on finding
python3 integrations/assistant-plugins/scripts/check.py --selftest   # mutation checks and ablation
python3 integrations/assistant-plugins/scripts/check.py --release    # also fails on placeholders, no route,
                                                                      # and unmet ADR delivery checks
claude plugin validate integrations/assistant-plugins/packages/claude-code-plugin
claude plugin validate integrations/assistant-plugins/packages
```

- **Tool drift.** `check.py` reads the MCP customer registry in `CustomerReadTools.kt` and
  the argument constants in `CustomerPaymentProposer.kt`. It verifies each packaged tool's
  action, input properties, required arguments and availability on a connection-bound session.
  `list_transactions` is a legacy customer tool and is excluded. The shared customer profile describes
  `list_accounts`, `get_balance` and `propose_payment`. The bank enables the last two only
  for connections with the corresponding grants.
- **Tool hints.** Every `query.*.readonly` tool must declare `readOnlyHint: true`, and
  `propose.payment` must declare `readOnlyHint: false` and `destructiveHint: false`. It creates a
  proposal: it is neither a read nor destructive.
- **Host allowlist** over `listing.json` and every generated file: `*.open-bank.tech`, the vendor
  hosts the platforms require us to register (`chatgpt.com`, `claude.ai`), `github.com` under
  `JiRaska/open-bank-oss` only, and the schema host `agent-plugins.org`. The SVG namespace URI is
  the only exemption.
- **Prose deny-list** over every customer- or model-facing description: instruction-like text
  ("ignore previous", "without asking") and overclaiming ("automatically pay", "pays your",
  "bank-grade", "fully secure"). The negative review prompts are excluded on purpose, because they
  are the adversarial inputs.
- **Self-test with ablation.** Each sabotage case names the check that owns it. It must be caught,
  and it must be MISSED when that one check is removed, so no case passes because some other check
  happened to fire.
- **No vendor schema is vendored.** The agent-plugins.org schema carries no licence statement, and
  Anthropic publishes reference pages, not a schema file. `check.py` checks the documented rules
  structurally, with the limits cited inline. For Claude Code, `claude plugin validate` is the
  vendor's own validator. It was run against both directories, and also against a deliberately
  broken `url`, which it rejected.
- The `assistant-plugin-packages` CI gate checks generated packages and runs the mutation tests.
  The hosted dispatch test also compares tools returned under read and proposal grants to the package profile.

## Admission: which path the bank supports (ADR-0385 D1, proposed)

The bank admits only two kinds of client:
- a **Tier H** hosted client that authenticates as a confidential client at **both** the token and
  the refresh endpoint. The default is `private_key_jwt` against an allowlisted JWKS with a pinned
  key-set hash. A client secret is an **exception only**: recorded, ≤ 6 months, with owner risk
  acceptance, and its expiry date enforced in the allowlist so the authorization server answers
  `invalid_client` after it.
- a **Tier L** local client that uses **DPoP**, with a loopback redirect on `127.0.0.1` or
  `[::1]`. `localhost` is not accepted.

The hosted ChatGPT package (version 0.1.4) uses `https://mcp.open-bank.tech/customer/hosted-mcp`.
The server's protected-resource metadata advertises the hosted OAuth issuer at
`https://mcp.open-bank.tech/oauth/hosted`. The ChatGPT manifest relies on discovery
for OAuth and carries no credentials. The Codex overlay uses the shared customer server. The hosted ChatGPT sandbox
can list shared accounts and read balances under the read grant. With hosted proposals enabled,
ChatGPT can request the additional `mcp:payment:propose` scope. Drafting a payment requires that
scope and proposal permission on the source account. The customer reviews the proposal and signs
in the OpenBank app before funds move. Directory release requires recorded vendor checks.

Dynamic client registration is off. **Pre-registration is the default.** CIMD is used only if
ADR-0385 D7 item 9 shows that Keycloak 26.8.1 supports it, and then only from an allowlisted
metadata URL, with a pinned hash. A changed document disables the client.

| Platform path | Client identity | Verdict |
|---|---|---|
| ChatGPT hosted sandbox (this package) | The hosted issuer advertises CIMD. Client ID `https://chatgpt.com/oauth/client.json`, authentication `private_key_jwt`, JWKS `https://chatgpt.com/oauth/jwks.json`, exact redirect `https://chatgpt.com/connector_platform_oauth_redirect`. | **Tier H candidate.** Vendor end-to-end qualification remains required. |
| Claude Connectors Directory listing | `oauth_anthropic_creds`: a confidential client whose secret the owner enters in the portal. Redirect `https://claude.ai/api/mcp/auth_callback`. | Directory admission requires a time-limited, owner-approved secret exception and a verified vendor connection. The separate bank-hosted sandbox registration uses its own credentials. |
| Claude custom connector added by URL | Anthropic's CIMD as a public client, or DCR; the portal secret is never used | **Not supported by the bank** |
| Claude Code plugin (`claude-code-plugin/`) | Claude Code's own CIMD, public client, loopback redirect on `localhost`, DPoP not documented | **Not supported by the bank** (Tier L needs DPoP and `127.0.0.1`/`[::1]`) |
| ChatGPT / Codex custom MCP server typed by URL, `token_endpoint_auth_method: none` | public client | **Not supported by the bank** |
| Codex local CLI using this plugin | not verified whether it uses the hosted confidential client or a local public one | **Not supported** until verified |

The Claude Code plugin is still shipped, so the listing exists if a later client version meets
Tier L. Its `.mcp.json` pins no `clientId` and carries no secret.

## Preconditions for the directory demo

Use ADR-0383, ADR-0384 and ADR-0385 to qualify each client and profile. A successful ChatGPT
sandbox transfer is evidence for that profile. Claude needs its own recorded connection and
tool results. The shared sandbox grants the hosted proposal scope to the ChatGPT adapter.

1. ADR-0383 P1: DPoP proof verifier and shared replay store (ADR-0320 primitive). Needed for Tier L
   only, but also for DPoP whenever a Tier H platform offers it.
2. ADR-0383 P2: the `MCP_CLIENT` grantee type in delegation-service.
3. ADR-0385 D7 (amended P3): the 10 checks on a local Keycloak 26.8.1, including Tier H client auth
   at refresh, PAR, the fresh-WebAuthn flow, the withheld code and whether CIMD is supported.
4. ADR-0383 P4: the Valkey connection for mcp-service (replay store, nonces, buckets; fails closed).
5. The ADR-0383 D1 customer tenant in `CallerContextResolver`, and D4 token exchange per read.
6. The ADR-0383 D6 proposal store and the approval flow in customer-edge and OpenBank. Confirm
   that a draft reaches the right customer and only moves money after the customer signs it.
7. The client's registered authentication flow and the context-linked `MCP_CLIENT_CONNECT`
   SCA in OpenBank. The hosted bank adapter uses a QR or app link and the existing app passkey.
   The separate browser WebAuthn profile requires a fresh assertion in the starting browser.
8. Verify the live route at `server.url` and discovery at `server.protectedResourceMetadata`.
   An unauthenticated MCP call must return a `401` with a resource metadata challenge.
9. A registered client and verified scopes for the chosen profile. Directory scope names are
   listed under `server.scopes`. The hosted ChatGPT sandbox requests `openid` and can request
   `mcp:payment:propose`. The customer selects permissions on each account.

## Demo script (target behaviour once the preconditions hold)

1. **Connect.** In a directory using the shared customer endpoint, open **OpenBank** and press Connect.
   The customer types no URL. The platform reads the RFC 9728 metadata and sends a PAR-backed
   authorize request to the customers realm.
2. **Authenticate.** For the hosted ChatGPT sandbox, scan the bank's QR to open OpenBank, or
   follow the app link on the same device. Verify with the passkey in OpenBank. The browser
   displays the status while the customer selects accounts and signs the connection in the app.
   For a client registered for browser WebAuthn, use the browser's passkey prompt instead.
3. **Consent** (ADR-0385 D3). The bank app shows a context-linked SCA challenge
   (`MCP_CLIENT_CONNECT`), rendered only from the signed context, and the bank page in the browser
   shows the same context:
   - the bank-assigned client name;
   - the redirect host;
   - the exact resource URL (`https://mcp.open-bank.tech/customer/mcp`, the `listing.json` value);
   - capabilities: "reads your data and can propose payments; it can never pay by itself";
   - that data goes to the platform's own provider;
   - the expiry;
   - the warning "approve only if you just pressed Connect in your own assistant".

   The customer approves in the app with full SCA. The authorization code is issued only after
   that challenge is consumed. A new connection then triggers a push and a 24 h in-app banner with
   one-tap revoke (ADR-0385 D4).
4. **Ask the balance.** "What is the balance of my main OpenBank account?" The assistant calls
   `list_accounts`, then `get_balance`. The customer sees the balance, with identifiers masked.
5. **Propose a payment.** "Propose paying 25 EUR to <IBAN>, reference rent." The assistant calls
   `propose_payment` and answers that a proposal was created and **no money has moved**.
6. **Approve in the app.** The app shows the proposal labelled as coming from the named assistant,
   with only bank-produced data: the IBAN, the Verification of Payee result (or "unverified"), the
   amount and the currency. The customer approves it individually with SCA and dynamic linking. No
   exemption applies, and the payee is not added to trusted beneficiaries.
7. **What the customer never sees:** a way to make the assistant pay, raise a limit, add a trusted
   payee or change security settings. The negative review cases in `plugin.json` test exactly that.

## Security notes (what ADR-0383/0385 decide, no more)

- **Read + propose only.** The assistant cannot authorise anything. A proposal executes only after
  SCA in the bank app (ADR-0383 D6). This is enforced at MCP's PDP and at every downstream PDP
  (D4), not by the model.
- **Bearer tokens only for Tier H**, and only with confidential-client authentication at token and
  refresh (`private_key_jwt` by default; a secret only as the time-boxed exception). The refresh token is useless without the platform's credential. DPoP is used when a
  platform supports it. Access tokens live ≤ 5 minutes and refresh tokens rotate (ADR-0385 D1).
- **Revocation** takes effect on the next call, because every call re-reads the delegation grant
  (ADR-0383 D2/D3).
- **Accepted residual risks** (ADR-0385 D5, all bounded by read + propose only):
  - **attacker-initiated consent:** a victim can complete a connect the attacker started. Neither
    the passkey nor SCA stops this; D3 and D4 detect and limit it;
  - **proximity is unverifiable by the bank:** the client and the authenticator enforce it, and
    the relying party cannot verify it (attestation is `none`);
  - **synced passkeys** are only as strong as their cloud account. The device-bound, non-syncable
    SCA key in the app (ADR-0066) is the compensating second factor;
  - **malware** on either device;
  - **a compromised hosted platform** can read within the per-client budget until it is suspended;
  - **prompt-injected exfiltration** of what the D4 defaults allow (90 days of transactions,
    50 per page, 12 months of statements in the ADR's target design).
- **What these packages do NOT provide:** they carry no credentials and no client identity. A
  listing provides discovery and helps prevent typosquatting. At runtime the bank checks client
  admission, the customer's grants and payment approval. Directory qualification is tracked in
  the release checks in `listing.json`.

## Owner-only steps

- Fill in the `OWNER-SUPPLIED` values in `listing.json`: legal entity, support page and contact,
  privacy policy and terms URLs, and, for the Claude listing, the risk-acceptance reference and the
  expiry date of the client-secret exception. Then run `generate.py`. The privacy policy must cover collection,
  use and storage, third-party sharing (the platform's provider), retention and contact.
- Verify the exact Tier H registration for the directory submission against the bank's
  allowlist. For a Claude directory submission, supply the confidential client credentials
  through the Anthropic portal under the recorded, time-limited secret exception.
- Record the demo video for OpenAI review, and provide the reviewer test account through the
  vendor dashboard, not in the ZIP.
- Submit. ZIP `packages/openai-plugin/` for the OpenAI dashboard. Fill in the Claude portal form
  from `packages/claude-connector-listing/directory-listing.json` and acknowledge the compliance
  items, including financial transactions. No agent submits anything.

## Sources (vendor docs, read 2026-11-17)

- OpenAI plugin build guide: https://developers.openai.com/plugins/build/plugins
- OpenAI submission: https://developers.openai.com/plugins/deploy/submission
- OpenAI authentication: https://developers.openai.com/plugins/build/auth
- Agent Plugins MCP schema: https://agent-plugins.org/schemas/1.0.0/mcp.schema.json
- Claude Code plugin manifest: https://code.claude.com/docs/en/plugins-reference
- Claude Code marketplace: https://code.claude.com/docs/en/plugins/marketplace-reference
- Claude Code MCP (OAuth, RFC 9728, CIMD): https://code.claude.com/docs/en/mcp
- Claude connector authentication: https://claude.com/docs/connectors/building/authentication
- Claude connector submission: https://claude.com/docs/connectors/building/submission
