# Changelog

## [0.31.5](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.31.4...mcp-service-v0.31.5) (2026-12-26)


### Security

* **mcp:** require the customer-tenant token audience ([#17835](https://github.com/JiRaska/open-bank-oss/issues/17835)) ([#20542](https://github.com/JiRaska/open-bank-oss/issues/20542)) ([886cefb](https://github.com/JiRaska/open-bank-oss/commit/886cefb0a462454a85126bef8fda5f605386e62f))

## [0.31.4](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.31.3...mcp-service-v0.31.4) (2026-12-25)


### Bug Fixes

* **infra:** stop MCP rest clients from calling localhost ([#20205](https://github.com/JiRaska/open-bank-oss/issues/20205)) ([7d62bf8](https://github.com/JiRaska/open-bank-oss/commit/7d62bf867071a7a00ed0683960043f4edb816613))
* **mcp-service:** remove the expired Claude sandbox client ([#20452](https://github.com/JiRaska/open-bank-oss/issues/20452)) ([97ced77](https://github.com/JiRaska/open-bank-oss/commit/97ced77357e49b6e057e219550ca446fe48d9815))

## [0.31.3](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.31.2...mcp-service-v0.31.3) (2026-12-19)


### Bug Fixes

* **mcp:** look up domestic payments when SEPA answers 404 ([#19384](https://github.com/JiRaska/open-bank-oss/issues/19384)) ([62d89f3](https://github.com/JiRaska/open-bank-oss/commit/62d89f39be8daf5efd19dfdac1244cb16cb00311)), closes [#19337](https://github.com/JiRaska/open-bank-oss/issues/19337)

## [0.31.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.31.1...mcp-service-v0.31.2) (2026-12-18)


### Bug Fixes

* **mcp:** classify transaction exchangeLegs in the PII masker ([#19290](https://github.com/JiRaska/open-bank-oss/issues/19290)) ([5cdf287](https://github.com/JiRaska/open-bank-oss/commit/5cdf28702c3a594677441ce2c207b630664f3cd9)), closes [#19287](https://github.com/JiRaska/open-bank-oss/issues/19287)

## [0.31.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.31.0...mcp-service-v0.31.1) (2026-12-12)


### Bug Fixes

* **mcp:** classify account restrictionReason in the PII masker ([#18620](https://github.com/JiRaska/open-bank-oss/issues/18620)) ([fb610ff](https://github.com/JiRaska/open-bank-oss/commit/fb610ffd5651e55d18178d97368d104669957c6d))

## [0.31.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.30.2...mcp-service-v0.31.0) (2026-12-10)


### Features

* **mcp-service:** bind hosted payment drafts to signed consent profiles ([#18416](https://github.com/JiRaska/open-bank-oss/issues/18416)) ([3d1bd06](https://github.com/JiRaska/open-bank-oss/commit/3d1bd06273047ae68360b86580ee0a7b978484f2))

## [0.30.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.30.1...mcp-service-v0.30.2) (2026-12-09)


### Bug Fixes

* **mcp-service:** make outbox cutover pause provable ([#18427](https://github.com/JiRaska/open-bank-oss/issues/18427)) ([cb69bc7](https://github.com/JiRaska/open-bank-oss/commit/cb69bc77a802355fc95ebfc310cdda210a6ae396))

## [0.30.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.30.0...mcp-service-v0.30.1) (2026-12-08)


### Security

* **delegation:** stage MCP transport guard in report mode ([#18398](https://github.com/JiRaska/open-bank-oss/issues/18398)) ([806afae](https://github.com/JiRaska/open-bank-oss/commit/806afae012e6e3e0f655863e7851789f5e937ba8))

## [0.30.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.29.2...mcp-service-v0.30.0) (2026-12-08)


### Features

* **transaction:** clear inter-branch payments through Ledger branch books ([#17055](https://github.com/JiRaska/open-bank-oss/issues/17055)) ([51d7f28](https://github.com/JiRaska/open-bank-oss/commit/51d7f28236e54cc184032fd35d503a4a2871c867))

## [0.29.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.29.1...mcp-service-v0.29.2) (2026-12-08)


### Bug Fixes

* **mcp:** fail closed when consent validation omits grantedAccounts ([#17971](https://github.com/JiRaska/open-bank-oss/issues/17971)) ([92fd753](https://github.com/JiRaska/open-bank-oss/commit/92fd753a2941a7086e80445b6df1c396439d13ca))
* **mcp:** read-only account client surface and wholesale detail redaction ([#17983](https://github.com/JiRaska/open-bank-oss/issues/17983)) ([5481594](https://github.com/JiRaska/open-bank-oss/commit/54815942c57ffa5cef536fdb9aca6cfe791e6631))

## [0.29.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.29.0...mcp-service-v0.29.1) (2026-12-06)


### Bug Fixes

* **mcp-service:** back every advertised capability and stop dev mode copying the repo ([#18022](https://github.com/JiRaska/open-bank-oss/issues/18022)) ([57e5478](https://github.com/JiRaska/open-bank-oss/commit/57e5478be36789a0b609e5e62cd1dfbb0a3f200f))

## [0.29.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.28.0...mcp-service-v0.29.0) (2026-12-06)


### Features

* **mcp-service:** add read-only markets.* tools and the market-analyst charter ([#18055](https://github.com/JiRaska/open-bank-oss/issues/18055)) ([b14e1ea](https://github.com/JiRaska/open-bank-oss/commit/b14e1ea085d2970091fd76d635fa2efb332cda3a))

## [0.28.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.27.0...mcp-service-v0.28.0) (2026-12-05)


### Features

* **delegation:** MCP connection activity, client name and last use ([#18001](https://github.com/JiRaska/open-bank-oss/issues/18001)) ([f843a3b](https://github.com/JiRaska/open-bank-oss/commit/f843a3b91dde0655c3968cf2a64ac6136906e055))


### Security

* **mcp-service:** relay spending-mandate refusals as fixed text ([#17982](https://github.com/JiRaska/open-bank-oss/issues/17982)) ([14971ac](https://github.com/JiRaska/open-bank-oss/commit/14971ac87c3341604a2a6054a9b0de751fcd7e6d))
* **mcp:** Sentinel HA replay store with a replay epoch fence ([#17992](https://github.com/JiRaska/open-bank-oss/issues/17992)) ([7d550dd](https://github.com/JiRaska/open-bank-oss/commit/7d550ddd501bbb3852a9194f7c82d630163e1cad))

## [0.27.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.26.2...mcp-service-v0.27.0) (2026-12-04)


### Features

* **mcp:** serve MCP revisions 2025-06-18 and 2026-07-28 side by side ([#17989](https://github.com/JiRaska/open-bank-oss/issues/17989)) ([5454960](https://github.com/JiRaska/open-bank-oss/commit/54549608ee6016884b7861476415ce02eed8aa52))

## [0.26.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.26.1...mcp-service-v0.26.2) (2026-12-04)


### Bug Fixes

* **mcp:** circuit-break the downstream read clients ([#18024](https://github.com/JiRaska/open-bank-oss/issues/18024)) ([e719c66](https://github.com/JiRaska/open-bank-oss/commit/e719c669d5c85a45dd2552069e04d544831083cb))

## [0.26.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.26.0...mcp-service-v0.26.1) (2026-12-02)


### Bug Fixes

* **mcp-service:** measure customer discovery and read objectives ([#17704](https://github.com/JiRaska/open-bank-oss/issues/17704)) ([0b67a66](https://github.com/JiRaska/open-bank-oss/commit/0b67a6679d8859ddee2572100762d569a7f7cb68))

## [0.26.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.25.1...mcp-service-v0.26.0) (2026-12-01)


### Features

* **mcp-service,delegation-service:** expose hosted payment proposal status ([#17683](https://github.com/JiRaska/open-bank-oss/issues/17683)) ([ab7d927](https://github.com/JiRaska/open-bank-oss/commit/ab7d927d31b6797bde63b29c2a1aa14a4e99dd0f))

## [0.25.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.25.0...mcp-service-v0.25.1) (2026-12-01)


### Security

* **infra:** pin resource servers to ES256 Keycloak tokens ([#17709](https://github.com/JiRaska/open-bank-oss/issues/17709)) ([b397bc6](https://github.com/JiRaska/open-bank-oss/commit/b397bc63c544b863a3935bfca0817f4c0b1c7521))
* **mcp-service:** accept EC P-256 bank signing pins in hosted custody ([#17714](https://github.com/JiRaska/open-bank-oss/issues/17714)) ([db5752e](https://github.com/JiRaska/open-bank-oss/commit/db5752eb3b99cf6d6a1de5a6ca910480e19e8b57))

## [0.25.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.24.1...mcp-service-v0.25.0) (2026-12-01)


### Features

* **mcp-service:** alert when the customer replay store cannot accept writes ([#17691](https://github.com/JiRaska/open-bank-oss/issues/17691)) ([b346fec](https://github.com/JiRaska/open-bank-oss/commit/b346fec42f606c42d173573a738afa304f72151e))


### Bug Fixes

* **mcp-service:** apply shared formatting to customer read results ([#17689](https://github.com/JiRaska/open-bank-oss/issues/17689)) ([3d11df7](https://github.com/JiRaska/open-bank-oss/commit/3d11df7ed4b97015cdf08f8529a78caf0e9ddea4))

## [0.24.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.24.0...mcp-service-v0.24.1) (2026-11-30)


### Bug Fixes

* **keycloak:** declare ChatGPT hosted proposal consent ([#17619](https://github.com/JiRaska/open-bank-oss/issues/17619)) ([f4ec70e](https://github.com/JiRaska/open-bank-oss/commit/f4ec70e81e9fdba5354a94a0675fe7e564acf8ee))

## [0.24.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.23.1...mcp-service-v0.24.0) (2026-11-30)


### Features

* **mcp-service:** separate 90-day client balance consent from login ([#17551](https://github.com/JiRaska/open-bank-oss/issues/17551)) ([6b2a817](https://github.com/JiRaska/open-bank-oss/commit/6b2a817270000e1b1ee661de9630b8752bd86a7b))


### Bug Fixes

* **mcp-service:** handle ChatGPT proposal routing metadata ([#17621](https://github.com/JiRaska/open-bank-oss/issues/17621)) ([1a4a002](https://github.com/JiRaska/open-bank-oss/commit/1a4a00297acfc092f797f2cce4bd0b5ccccaa9d3))
* **mcp-service:** request proposal scope in initial hosted challenge ([#17617](https://github.com/JiRaska/open-bank-oss/issues/17617)) ([1314124](https://github.com/JiRaska/open-bank-oss/commit/1314124bf6bedeafb1211fa0d8886957860ac11b))

## [0.23.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.23.0...mcp-service-v0.23.1) (2026-11-29)


### Bug Fixes

* **mcp-service:** advertise hosted payment proposal scope ([#17609](https://github.com/JiRaska/open-bank-oss/issues/17609)) ([178f2ed](https://github.com/JiRaska/open-bank-oss/commit/178f2ede488ed0cb290d035747f6c26a44577f75))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.22.4...mcp-service-v0.23.0) (2026-11-29)


### Features

* **mcp-service:** prepare hosted payment drafts with app approval ([#17545](https://github.com/JiRaska/open-bank-oss/issues/17545)) ([6948ac4](https://github.com/JiRaska/open-bank-oss/commit/6948ac4103ff2f3d225a017d0b3d191044efe5c5))
* **mcp-service:** prepare own-account transfers for native approval ([#17562](https://github.com/JiRaska/open-bank-oss/issues/17562)) ([462001c](https://github.com/JiRaska/open-bank-oss/commit/462001c695e021a8f1155746ff6552f0e04e4689))

## [0.22.4](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.22.3...mcp-service-v0.22.4) (2026-11-29)


### Bug Fixes

* **mcp-service:** discover accounts approved for balance ([#17527](https://github.com/JiRaska/open-bank-oss/issues/17527)) ([b25a956](https://github.com/JiRaska/open-bank-oss/commit/b25a9566aa3768cb9f8e36a5280f72ca8a87c085)), closes [#16590](https://github.com/JiRaska/open-bank-oss/issues/16590)

## [0.22.3](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.22.2...mcp-service-v0.22.3) (2026-11-28)


### Bug Fixes

* **mcp-service:** negotiate hosted RPC capabilities accurately ([#17497](https://github.com/JiRaska/open-bank-oss/issues/17497)) ([b9f96bd](https://github.com/JiRaska/open-bank-oss/commit/b9f96bd2a1e80b161ad824e13486998560480a69))

## [0.22.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.22.1...mcp-service-v0.22.2) (2026-11-28)


### Bug Fixes

* **mcp-service:** keep Keycloak refresh credentials opaque ([#17484](https://github.com/JiRaska/open-bank-oss/issues/17484)) ([292f1e2](https://github.com/JiRaska/open-bank-oss/commit/292f1e2ee210e0bb57cd523d5a71bc30c0a50b28))

## [0.22.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.22.0...mcp-service-v0.22.1) (2026-11-26)


### Bug Fixes

* **mcp-service:** admit scoped ChatGPT OAuth registration ([#17377](https://github.com/JiRaska/open-bank-oss/issues/17377)) ([3c22575](https://github.com/JiRaska/open-bank-oss/commit/3c225753d9ee64f8b0a8ecadf2b856d78b91759e))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.21.0...mcp-service-v0.22.0) (2026-11-26)


### Features

* **mcp-service:** bridge hosted OAuth to native bank approval ([#17364](https://github.com/JiRaska/open-bank-oss/issues/17364)) ([125f689](https://github.com/JiRaska/open-bank-oss/commit/125f6898c3738fcab6fda6a1c71b296582551047))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.20.0...mcp-service-v0.21.0) (2026-11-26)


### Features

* **infra:** connect hosted MCP OAuth through the native bank passkey ([#17327](https://github.com/JiRaska/open-bank-oss/issues/17327)) ([ceb01bb](https://github.com/JiRaska/open-bank-oss/commit/ceb01bb689e593447527363b86b16f5a4439709b))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.19.0...mcp-service-v0.20.0) (2026-11-25)


### Features

* **mcp-service:** declare hosted ChatGPT and Claude registrations ([#17242](https://github.com/JiRaska/open-bank-oss/issues/17242)) ([8b6dcdb](https://github.com/JiRaska/open-bank-oss/commit/8b6dcdbf7b0e90a20decc645fa2a365a065ce7a6))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.7...mcp-service-v0.19.0) (2026-11-24)


### Features

* **mcp-service:** support hosted Tier H balance authorization ([#17232](https://github.com/JiRaska/open-bank-oss/issues/17232)) ([619f58b](https://github.com/JiRaska/open-bank-oss/commit/619f58bb7c49fd6a3aaf39d501f66acbc54d0a8e))

## [0.18.7](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.6...mcp-service-v0.18.7) (2026-11-24)


### Security

* **mcp-service:** customer propose_payment records a PENDING proposal in the delegation store ([#16864](https://github.com/JiRaska/open-bank-oss/issues/16864)) ([fbd7c36](https://github.com/JiRaska/open-bank-oss/commit/fbd7c36b10e02983ca8100132fa121f80f55ae4b))

## [0.18.6](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.5...mcp-service-v0.18.6) (2026-11-23)


### Security

* **mcp-service:** caller-scoped opaque accountRef for MCP tool chaining ([#16863](https://github.com/JiRaska/open-bank-oss/issues/16863)) ([cdd8413](https://github.com/JiRaska/open-bank-oss/commit/cdd8413840c923f2d5f56a80f5c9615b55a94ab9))

## [0.18.5](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.4...mcp-service-v0.18.5) (2026-11-23)


### Security

* **mcp-service:** read customer accounts only under an active MCP_CLIENT grant ([#16800](https://github.com/JiRaska/open-bank-oss/issues/16800)) ([0a30252](https://github.com/JiRaska/open-bank-oss/commit/0a302528fcb2bb609ba297218b978d841335d001))

## [0.18.4](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.3...mcp-service-v0.18.4) (2026-11-22)


### Security

* **mcp-service:** shared fail-closed Valkey DPoP replay store and budgets ([#16791](https://github.com/JiRaska/open-bank-oss/issues/16791)) ([49b0b6c](https://github.com/JiRaska/open-bank-oss/commit/49b0b6cb70d888ef9cd468d203fb309f676b8789))

## [0.18.3](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.2...mcp-service-v0.18.3) (2026-11-22)


### Security

* **mcp-service:** refuse customer credentials on the staff root ([#17086](https://github.com/JiRaska/open-bank-oss/issues/17086)) ([30cb2eb](https://github.com/JiRaska/open-bank-oss/commit/30cb2eb1bbeee575d9a8c21396edd718ae5b16b8))

## [0.18.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.1...mcp-service-v0.18.2) (2026-11-22)


### Security

* **mcp:** sanitise free text in tool results (ADR-0383 D7) ([#16637](https://github.com/JiRaska/open-bank-oss/issues/16637)) ([5afbbc4](https://github.com/JiRaska/open-bank-oss/commit/5afbbc4268b7554a615d5bcef9689a5759f997e1))

## [0.18.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.18.0...mcp-service-v0.18.1) (2026-11-22)


### Security

* **mcp-service:** cap subject-less audit keys per network allocation ([#17022](https://github.com/JiRaska/open-bank-oss/issues/17022)) ([54d3b13](https://github.com/JiRaska/open-bank-oss/commit/54d3b13485c5c80dde182664809845958749f99d))
* **mcp:** admit MCP clients by allowlist tier in the customers realm ([#16664](https://github.com/JiRaska/open-bank-oss/issues/16664)) ([5fb6813](https://github.com/JiRaska/open-bank-oss/commit/5fb681320dc1bd4c411e9a4493c287c256c1d8d4))
* **mcp:** edge trusted by mTLS identity; customer channel on its own DPoP-only root ([#17004](https://github.com/JiRaska/open-bank-oss/issues/17004)) ([2606221](https://github.com/JiRaska/open-bank-oss/commit/2606221c33b356b4e9d946d6b5af94916e794998))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.11...mcp-service-v0.18.0) (2026-11-21)


### Features

* **mcp-service:** ADR-0384 slice 1 — customer MCP channel metrics, alerts and admin view ([#16779](https://github.com/JiRaska/open-bank-oss/issues/16779)) ([c421931](https://github.com/JiRaska/open-bank-oss/commit/c4219319f7fa372e8899c4a775ce3fa99c626299))

## [0.17.11](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.10...mcp-service-v0.17.11) (2026-11-20)


### Security

* **mcp-service:** admit customer-realm tokens on a DPoP-bound channel ([#16721](https://github.com/JiRaska/open-bank-oss/issues/16721)) ([1223f79](https://github.com/JiRaska/open-bank-oss/commit/1223f7981e477f48e1c57c911a597c4645009c37))

## [0.17.10](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.9...mcp-service-v0.17.10) (2026-11-18)


### Security

* **mcp:** bound JSON-RPC input before dispatch, audit and downstream calls ([#16644](https://github.com/JiRaska/open-bank-oss/issues/16644)) ([6c37533](https://github.com/JiRaska/open-bank-oss/commit/6c3753381a47674a0c9b2971fd5f1b6a23e157da))

## [0.17.9](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.8...mcp-service-v0.17.9) (2026-11-17)


### Security

* **mcp:** require this server's audience on every /mcp token ([#16626](https://github.com/JiRaska/open-bank-oss/issues/16626)) ([800e795](https://github.com/JiRaska/open-bank-oss/commit/800e795e2292ea193bd1cad63862d024aaba716e)), closes [#16622](https://github.com/JiRaska/open-bank-oss/issues/16622) [#16590](https://github.com/JiRaska/open-bank-oss/issues/16590)

## [0.17.8](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.7...mcp-service-v0.17.8) (2026-11-17)


### Bug Fixes

* **mcp:** throttle before policy for call and list, bound flood audit, cap body size ([#16596](https://github.com/JiRaska/open-bank-oss/issues/16596)) ([fb6600c](https://github.com/JiRaska/open-bank-oss/commit/fb6600cb1abe6c01bebdc485c9a1de6521d4d6fa))

## [0.17.7](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.6...mcp-service-v0.17.7) (2026-11-07)


### Bug Fixes

* **admin-ui,mcp-service:** align remaining domain consumers ([#15040](https://github.com/JiRaska/open-bank-oss/issues/15040)) ([7e5b6d5](https://github.com/JiRaska/open-bank-oss/commit/7e5b6d552d94dd952dc1e5e0a549439e87896a18))

## [0.17.6](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.5...mcp-service-v0.17.6) (2026-10-16)


### Security

* **opa:** authorize machines by the verified service_account flag (phase 2 of 2, gated on [#12538](https://github.com/JiRaska/open-bank-oss/issues/12538) rollout) ([#12537](https://github.com/JiRaska/open-bank-oss/issues/12537)) ([abf3aff](https://github.com/JiRaska/open-bank-oss/commit/abf3aff4f24fd170a6e1641b3008f9e4648a9572))

## [0.17.5](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.4...mcp-service-v0.17.5) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.17.4](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.3...mcp-service-v0.17.4) (2026-10-14)


### Security

* **libs-runtime:** send OPA a verified service_account flag (phase 1 of 2) ([#12538](https://github.com/JiRaska/open-bank-oss/issues/12538)) ([3a8493a](https://github.com/JiRaska/open-bank-oss/commit/3a8493a7d8640b0baf252a879c1a908bd19587e2))

## [0.17.3](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.2...mcp-service-v0.17.3) (2026-09-29)


### Security

* **agent:** own M2M identities for the reads that still needed ROLE_OPERATOR ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 8) ([#11454](https://github.com/JiRaska/open-bank-oss/issues/11454)) ([9d20502](https://github.com/JiRaska/open-bank-oss/commit/9d205029f5f71b15427134a8e7140201f63ec13d))

## [0.17.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.1...mcp-service-v0.17.2) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.17.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.17.0...mcp-service-v0.17.1) (2026-09-23)


### Security

* **agent:** own M2M identities for the AI-agent reads and the statement search ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 7) ([#10551](https://github.com/JiRaska/open-bank-oss/issues/10551)) ([5a25631](https://github.com/JiRaska/open-bank-oss/commit/5a25631fffd69f9f5ea653d36b5b5718bb35e951))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.16.0...mcp-service-v0.17.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.15.1...mcp-service-v0.16.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))

## [0.15.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.15.0...mcp-service-v0.15.1) (2026-08-13)


### Security

* **mcp-service:** record CVE-2025-14969 VEX verdict as affected ([#4536](https://github.com/JiRaska/open-bank-oss/issues/4536)) ([40f01ad](https://github.com/JiRaska/open-bank-oss/commit/40f01ad45539bd81a0de5f46758aa2b34f1a85bd)), closes [#4443](https://github.com/JiRaska/open-bank-oss/issues/4443) [#4533](https://github.com/JiRaska/open-bank-oss/issues/4533)

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.14.5...mcp-service-v0.15.0) (2026-08-07)


### Features

* **mcp-service:** add statement and payment confirmation query tools ([#4127](https://github.com/JiRaska/open-bank-oss/issues/4127)) ([98841b4](https://github.com/JiRaska/open-bank-oss/commit/98841b41dafd900429141744f3f3f57b1f0fa1b6))

## [0.14.5](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.14.4...mcp-service-v0.14.5) (2026-08-06)


### Bug Fixes

* **mcp:** refuse propose_payment instead of answering PROPOSED for a proposal nobody recorded ([#3900](https://github.com/JiRaska/open-bank-oss/issues/3900)) ([dcefe12](https://github.com/JiRaska/open-bank-oss/commit/dcefe12e284c29d2f230d0b8c11d92cd475c3ee2)), closes [#2414](https://github.com/JiRaska/open-bank-oss/issues/2414)

## [0.14.4](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.14.3...mcp-service-v0.14.4) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.14.3](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.14.2...mcp-service-v0.14.3) (2026-08-02)


### Bug Fixes

* **mcp:** forward attributes through the rest.rego agent-charter bridge ([#3315](https://github.com/JiRaska/open-bank-oss/issues/3315)) ([4d1ef53](https://github.com/JiRaska/open-bank-oss/commit/4d1ef53ce25e705fa215fcab83ac627d4ee449b0))

## [0.14.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.14.1...mcp-service-v0.14.2) (2026-08-02)


### Bug Fixes

* **mcp:** key an agent session by the token's sub, not by a name an admin can change ([#3242](https://github.com/JiRaska/open-bank-oss/issues/3242)) ([7ef9ed1](https://github.com/JiRaska/open-bank-oss/commit/7ef9ed198a58ab192742c7ca7ef662bf87325662)), closes [#3182](https://github.com/JiRaska/open-bank-oss/issues/3182)

## [0.14.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.14.0...mcp-service-v0.14.1) (2026-07-31)


### Bug Fixes

* **mcp:** resolve the staff OBO identity end-to-end (ADR-0224, E2E [#2750](https://github.com/JiRaska/open-bank-oss/issues/2750)) ([#2946](https://github.com/JiRaska/open-bank-oss/issues/2946)) ([ff154eb](https://github.com/JiRaska/open-bank-oss/commit/ff154ebdb9310400f53a9aee5cf44c8d6ad92c69))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.13.0...mcp-service-v0.14.0) (2026-07-31)


### Features

* **mcp:** agent sessions become stateful — store, lifecycle, live OBO validation (ADR-0224 D2) ([#2843](https://github.com/JiRaska/open-bank-oss/issues/2843)) ([45b7d87](https://github.com/JiRaska/open-bank-oss/commit/45b7d870a752fbd9a3b590b10a5f27f49715d4fb))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.12.0...mcp-service-v0.13.0) (2026-07-31)


### Features

* **mcp:** accept staff OBO tokens behind mcp.obo.enabled (ADR-0224 phase 1b) ([#2763](https://github.com/JiRaska/open-bank-oss/issues/2763)) ([64c2d5e](https://github.com/JiRaska/open-bank-oss/commit/64c2d5e78b687a5ae707ae8dbc15fae90c69533d))
* **mcp:** stamp every MCP audit event with channel, act chain and session id (ADR-0226 D2) ([#2760](https://github.com/JiRaska/open-bank-oss/issues/2760)) ([020ac77](https://github.com/JiRaska/open-bank-oss/commit/020ac773a1ccf8ac021f18aed4eb42a2ed8c89b7))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.11.0...mcp-service-v0.12.0) (2026-07-31)


### Features

* **mcp:** policy-filtered tools/list — capability-shaped discovery (ADR-0225) ([#2755](https://github.com/JiRaska/open-bank-oss/issues/2755)) ([8ff6911](https://github.com/JiRaska/open-bank-oss/commit/8ff69119df6d4515ffada73c41e6f8df81326ac1))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.10.0...mcp-service-v0.11.0) (2026-07-26)


### Features

* **mcp:** validate propose_payment's arguments server-side (T-T2) ([#2649](https://github.com/JiRaska/open-bank-oss/issues/2649)) ([08814c0](https://github.com/JiRaska/open-bank-oss/commit/08814c0511754a38a1a3e1ba4a545f5d5c8fe9f7)), closes [#2414](https://github.com/JiRaska/open-bank-oss/issues/2414)

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.9.2...mcp-service-v0.10.0) (2026-07-26)


### Features

* **mcp:** register the campaign-copilot's read-only reach tool, denied until granted ([#2639](https://github.com/JiRaska/open-bank-oss/issues/2639)) ([d405124](https://github.com/JiRaska/open-bank-oss/commit/d4051244b1f00729c2aa7746feb4d1dca3e49175)), closes [#2574](https://github.com/JiRaska/open-bank-oss/issues/2574)

## [0.9.2](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.9.1...mcp-service-v0.9.2) (2026-07-26)


### Security

* **mcp:** mark tool results as untrusted data, and bind the charter to the code ([#2610](https://github.com/JiRaska/open-bank-oss/issues/2610)) ([04ad12b](https://github.com/JiRaska/open-bank-oss/commit/04ad12b75b0f0014b549bf806cd337581d9977c9)), closes [#2412](https://github.com/JiRaska/open-bank-oss/issues/2412)

## [0.9.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.9.0...mcp-service-v0.9.1) (2026-07-26)


### Security

* **mcp:** enforce PROPOSED-only on the call path, not in whichever ProposalPort is bound ([#2498](https://github.com/JiRaska/open-bank-oss/issues/2498)) ([dc941f5](https://github.com/JiRaska/open-bank-oss/commit/dc941f5654c0b81ded3bca6d29534ae523cc70f7))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.8.0...mcp-service-v0.9.0) (2026-07-26)


### Features

* **mcp:** enforce the charter's data_scope.pii masking on every tool result ([#2481](https://github.com/JiRaska/open-bank-oss/issues/2481)) ([517a88f](https://github.com/JiRaska/open-bank-oss/commit/517a88f8e7f079ff95d7b97ee752ba1c3032e19b))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.7.0...mcp-service-v0.8.0) (2026-07-26)


### Features

* **mcp:** rate-limit tools/call per acting agent ([#2484](https://github.com/JiRaska/open-bank-oss/issues/2484)) ([152131d](https://github.com/JiRaska/open-bank-oss/commit/152131d1f5ff676eb51d28ae747be5b9aaa79dd0)), closes [#2409](https://github.com/JiRaska/open-bank-oss/issues/2409)

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.6.0...mcp-service-v0.7.0) (2026-07-25)


### Features

* **mcp:** remove the phase-1 placeholder identity and wire real read ports (ADR-0195 step 4) ([#2316](https://github.com/JiRaska/open-bank-oss/issues/2316)) ([9dc2089](https://github.com/JiRaska/open-bank-oss/commit/9dc2089bfcaaf012a2cabf8b20d0ccc790ba9992))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.5.0...mcp-service-v0.6.0) (2026-07-25)


### Features

* **mcp:** instrument tool-call outcomes, JSON-RPC methods and caller identity ([#2285](https://github.com/JiRaska/open-bank-oss/issues/2285)) ([889c4eb](https://github.com/JiRaska/open-bank-oss/commit/889c4eba204ff1997e783931803404c3563e2316)), closes [#2255](https://github.com/JiRaska/open-bank-oss/issues/2255)
* **mcp:** M2M OIDC client + downstream URLs for consent-validated read ports (ADR-0195 step 3) ([#2278](https://github.com/JiRaska/open-bank-oss/issues/2278)) ([8b0341c](https://github.com/JiRaska/open-bank-oss/commit/8b0341c4d788cb11855179d51ccef9eca99436be))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.4.0...mcp-service-v0.5.0) (2026-07-25)


### Features

* **mcp:** real consent-validated read ports, code-complete but not wired (ADR-0195 step 2) ([#2262](https://github.com/JiRaska/open-bank-oss/issues/2262)) ([ebe497f](https://github.com/JiRaska/open-bank-oss/commit/ebe497f60eb53540e43bcf846d1dde1904e9f82a))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.3.0...mcp-service-v0.4.0) (2026-07-25)


### Features

* **mcp:** resolve the acting agent + consent from the caller's OAuth token (ADR-0195 step 1) ([#2253](https://github.com/JiRaska/open-bank-oss/issues/2253)) ([3108b3a](https://github.com/JiRaska/open-bank-oss/commit/3108b3a81772599bd51378b4cb00479155804aac))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.2.1...mcp-service-v0.3.0) (2026-07-25)


### Features

* **mcp:** emit an AI-attributed audit event for every tools/call (ADR-0031 D5) ([#2222](https://github.com/JiRaska/open-bank-oss/issues/2222)) ([332a9a1](https://github.com/JiRaska/open-bank-oss/commit/332a9a17f97ba341436ff006eb4f0ef882935e77)), closes [#2207](https://github.com/JiRaska/open-bank-oss/issues/2207)

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.2.0...mcp-service-v0.2.1) (2026-07-25)


### Bug Fixes

* **mcp:** pin USER to numeric uid 100 so runAsNonRoot admits the pod ([#2137](https://github.com/JiRaska/open-bank-oss/issues/2137)) ([7623c9d](https://github.com/JiRaska/open-bank-oss/commit/7623c9d1f6f4ad4b6eb2af5999e3eb574553d54f))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/mcp-service-v0.1.0...mcp-service-v0.2.0) (2026-07-24)


### Features

* **mcp:** MCP server phase 1 — curated PSD2 tools behind the ADR-0034 PDP ([#1922](https://github.com/JiRaska/open-bank-oss/issues/1922)) ([#2104](https://github.com/JiRaska/open-bank-oss/issues/2104)) ([c04790d](https://github.com/JiRaska/open-bank-oss/commit/c04790d2a874820ab60fc2257bef455c8451d035))
