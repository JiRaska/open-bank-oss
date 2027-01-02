# Changelog

## [0.46.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.46.0...delegation-service-v0.46.1) (2027-01-02)


### Bug Fixes

* **delegation:** compare the initiator's signature with the held payment ([#20887](https://github.com/JiRaska/open-bank-oss/issues/20887)) ([787fd55](https://github.com/JiRaska/open-bank-oss/commit/787fd55c4530c0105586bce3fb2744603e149669))

## [0.46.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.45.1...delegation-service-v0.46.0) (2026-12-30)


### Features

* **delegation-service:** bind joint invoice signers to ordered document receipts ([#20762](https://github.com/JiRaska/open-bank-oss/issues/20762)) ([7956c19](https://github.com/JiRaska/open-bank-oss/commit/7956c1932294c488cd46d953cdd953c76e1be4e5))

## [0.45.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.45.0...delegation-service-v0.45.1) (2026-12-27)


### Bug Fixes

* **delegation:** treat an unknown party or SCA challenge as an answer ([#20651](https://github.com/JiRaska/open-bank-oss/issues/20651)) ([82a3285](https://github.com/JiRaska/open-bank-oss/commit/82a3285341bb71ac8d85bfda9bc40375a1916b6e))

## [0.45.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.44.2...delegation-service-v0.45.0) (2026-12-26)


### Features

* **delegation:** accept an approval challenge as the initiator's signature ([#20369](https://github.com/JiRaska/open-bank-oss/issues/20369)) ([4a3a662](https://github.com/JiRaska/open-bank-oss/commit/4a3a6627432a94a115984b8b58a129b76144a529)), refs [#15759](https://github.com/JiRaska/open-bank-oss/issues/15759)


### Bug Fixes

* **delegation:** bound the amounts of business-signing requests ([#20393](https://github.com/JiRaska/open-bank-oss/issues/20393)) ([07887ce](https://github.com/JiRaska/open-bank-oss/commit/07887ced7ac614ffb9efd20b5f06b173b6c7f126))

## [0.44.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.44.1...delegation-service-v0.44.2) (2026-12-23)


### Bug Fixes

* **delegation:** refuse a customer-edge call that omits the party header ([#20246](https://github.com/JiRaska/open-bank-oss/issues/20246)) ([af9bb8c](https://github.com/JiRaska/open-bank-oss/commit/af9bb8c14ccddbd8f9152ace6f461d8ad8a4db2d))

## [0.44.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.44.0...delegation-service-v0.44.1) (2026-12-19)


### Bug Fixes

* **delegation:** refuse on a downstream 404 instead of reporting an outage ([#19336](https://github.com/JiRaska/open-bank-oss/issues/19336)) ([5880dc7](https://github.com/JiRaska/open-bank-oss/commit/5880dc7b81fea10e7540280ecb3615adc07e439e))

## [0.44.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.43.0...delegation-service-v0.44.0) (2026-12-13)


### Features

* **delegation:** sign approval receipts as v2 ES256 + ML-DSA-87 behind a format switch ([#18614](https://github.com/JiRaska/open-bank-oss/issues/18614)) ([c8f071f](https://github.com/JiRaska/open-bank-oss/commit/c8f071f57fc855b82dfba0f38efd99a42d5be073))

## [0.43.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.42.0...delegation-service-v0.43.0) (2026-12-12)


### Features

* **delegation:** approval receipt v2 dual ES256 + ML-DSA-87 verification (ADR-0403 D3 step 1) ([#18551](https://github.com/JiRaska/open-bank-oss/issues/18551)) ([f41ec98](https://github.com/JiRaska/open-bank-oss/commit/f41ec98898b47ced53159c19b93769cd10e836ef))

## [0.42.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.41.0...delegation-service-v0.42.0) (2026-12-10)


### Features

* **mcp-service:** bind hosted payment drafts to signed consent profiles ([#18416](https://github.com/JiRaska/open-bank-oss/issues/18416)) ([3d1bd06](https://github.com/JiRaska/open-bank-oss/commit/3d1bd06273047ae68360b86580ee0a7b978484f2))

## [0.41.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.40.1...delegation-service-v0.41.0) (2026-12-09)


### Features

* **fraud:** shadow MCP proposal verdicts and approval evidence ([#18031](https://github.com/JiRaska/open-bank-oss/issues/18031)) ([f93a644](https://github.com/JiRaska/open-bank-oss/commit/f93a644cc72cdf2db7e7afa303e00bf0197b9759))

## [0.40.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.40.0...delegation-service-v0.40.1) (2026-12-08)


### Security

* **delegation:** stage MCP transport guard in report mode ([#18398](https://github.com/JiRaska/open-bank-oss/issues/18398)) ([806afae](https://github.com/JiRaska/open-bank-oss/commit/806afae012e6e3e0f655863e7851789f5e937ba8))

## [0.40.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.39.0...delegation-service-v0.40.0) (2026-12-08)


### Features

* **delegation:** customer MCP operator controls and connection lifecycle events ([#17995](https://github.com/JiRaska/open-bank-oss/issues/17995)) ([dd3d372](https://github.com/JiRaska/open-bank-oss/commit/dd3d372534a7c65e8b29091ba2f2cc08f0297c47))

## [0.39.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.38.0...delegation-service-v0.39.0) (2026-12-08)


### Features

* **delegation:** sign approval receipts after commit (ADR-0401) ([#18015](https://github.com/JiRaska/open-bank-oss/issues/18015)) ([c96e476](https://github.com/JiRaska/open-bank-oss/commit/c96e476abe92d51fae0b42b76cc16100ef277270))

## [0.38.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.37.0...delegation-service-v0.38.0) (2026-12-05)


### Features

* **delegation:** hash-link payment-proposal decisions into a producer audit chain ([#18009](https://github.com/JiRaska/open-bank-oss/issues/18009)) ([db3f90f](https://github.com/JiRaska/open-bank-oss/commit/db3f90fc0c308924ff8e5e5174823eac8a56223b))


### Security

* **delegation:** default mandate at connect, per-account scope shortening ([#18040](https://github.com/JiRaska/open-bank-oss/issues/18040)) ([ad5e948](https://github.com/JiRaska/open-bank-oss/commit/ad5e948f699b4889e9e6e90c14919dde24778606))
* **delegation:** enforce customer spending mandates on MCP payment proposals ([#17981](https://github.com/JiRaska/open-bank-oss/issues/17981)) ([9b32ee4](https://github.com/JiRaska/open-bank-oss/commit/9b32ee46ea7d42e3f274d7f1727e6d83143728c5))

## [0.37.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.36.1...delegation-service-v0.37.0) (2026-12-05)


### Features

* **customer-edge:** show MCP connection activity to the customer ([#18013](https://github.com/JiRaska/open-bank-oss/issues/18013)) ([a003ed6](https://github.com/JiRaska/open-bank-oss/commit/a003ed6152052f4b65221000d05f36f9f303a927))
* **delegation:** MCP connection activity, client name and last use ([#18001](https://github.com/JiRaska/open-bank-oss/issues/18001)) ([f843a3b](https://github.com/JiRaska/open-bank-oss/commit/f843a3b91dde0655c3968cf2a64ac6136906e055))

## [0.36.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.36.0...delegation-service-v0.36.1) (2026-12-04)


### Bug Fixes

* **delegation:** persist EXPIRED for unread payment proposals with a scheduled sweep ([#17975](https://github.com/JiRaska/open-bank-oss/issues/17975)) ([10ef3dd](https://github.com/JiRaska/open-bank-oss/commit/10ef3dd04ff90a90383de223f355718d3d01dd06))

## [0.36.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.35.0...delegation-service-v0.36.0) (2026-12-02)


### Features

* **delegation:** recover original domestic approval submissions ([#15732](https://github.com/JiRaska/open-bank-oss/issues/15732)) ([a809da9](https://github.com/JiRaska/open-bank-oss/commit/a809da9b3d48149c44407966535542c5de5e90a4))

## [0.35.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.34.0...delegation-service-v0.35.0) (2026-12-01)


### Features

* **delegation:** pin the statutory KYB authority contract ([#15708](https://github.com/JiRaska/open-bank-oss/issues/15708)) ([1cb58d4](https://github.com/JiRaska/open-bank-oss/commit/1cb58d413c78a4d0cf2a2ab28061728ab6c0b9c5))
* **mcp-service,delegation-service:** expose hosted payment proposal status ([#17683](https://github.com/JiRaska/open-bank-oss/issues/17683)) ([ab7d927](https://github.com/JiRaska/open-bank-oss/commit/ab7d927d31b6797bde63b29c2a1aa14a4e99dd0f))

## [0.34.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.33.0...delegation-service-v0.34.0) (2026-12-01)


### Features

* **delegation-service:** measure committed customer payment proposal decisions ([#17706](https://github.com/JiRaska/open-bank-oss/issues/17706)) ([ef1068f](https://github.com/JiRaska/open-bank-oss/commit/ef1068f4be86737905953b2d5ef1d4d4dca66352))


### Bug Fixes

* **delegation-service,admin-ui:** identify assistant grants in customer lookup ([#17707](https://github.com/JiRaska/open-bank-oss/issues/17707)) ([6cecf9a](https://github.com/JiRaska/open-bank-oss/commit/6cecf9a45819647ba877d4621fb71e7a1d2b591f))

## [0.33.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.32.0...delegation-service-v0.33.0) (2026-12-01)


### Features

* **delegation-service,admin-ui:** report active customer MCP grants and clients ([#17690](https://github.com/JiRaska/open-bank-oss/issues/17690)) ([9353bdc](https://github.com/JiRaska/open-bank-oss/commit/9353bdc46151d2a0eed89f0eb98c2eefd3771743))

## [0.32.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.31.0...delegation-service-v0.32.0) (2026-11-30)


### Features

* **mcp-service:** list verified identifiers for consented accounts ([#17631](https://github.com/JiRaska/open-bank-oss/issues/17631)) ([64cffd4](https://github.com/JiRaska/open-bank-oss/commit/64cffd44afaba332180d70cd8beff51b01eb00dd))

## [0.31.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.30.1...delegation-service-v0.31.0) (2026-11-30)


### Features

* **mcp-service:** separate 90-day client balance consent from login ([#17551](https://github.com/JiRaska/open-bank-oss/issues/17551)) ([6b2a817](https://github.com/JiRaska/open-bank-oss/commit/6b2a817270000e1b1ee661de9630b8752bd86a7b))

## [0.30.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.30.0...delegation-service-v0.30.1) (2026-11-29)


### Bug Fixes

* **delegation:** enforce hosted payment proposal scope on account selection ([#17596](https://github.com/JiRaska/open-bank-oss/issues/17596)) ([6914b38](https://github.com/JiRaska/open-bank-oss/commit/6914b38b760b47b0a79eccab9b9ffc43f505f6e6))

## [0.30.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.29.0...delegation-service-v0.30.0) (2026-11-29)


### Features

* **mcp-service:** prepare hosted payment drafts with app approval ([#17545](https://github.com/JiRaska/open-bank-oss/issues/17545)) ([6948ac4](https://github.com/JiRaska/open-bank-oss/commit/6948ac4103ff2f3d225a017d0b3d191044efe5c5))
* **mcp-service:** prepare own-account transfers for native approval ([#17562](https://github.com/JiRaska/open-bank-oss/issues/17562)) ([462001c](https://github.com/JiRaska/open-bank-oss/commit/462001c695e021a8f1155746ff6552f0e04e4689))

## [0.29.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.28.0...delegation-service-v0.29.0) (2026-11-26)


### Features

* **infra:** connect hosted MCP OAuth through the native bank passkey ([#17327](https://github.com/JiRaska/open-bank-oss/issues/17327)) ([ceb01bb](https://github.com/JiRaska/open-bank-oss/commit/ceb01bb689e593447527363b86b16f5a4439709b))

## [0.28.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.27.3...delegation-service-v0.28.0) (2026-11-24)


### Features

* **mcp-service:** support hosted Tier H balance authorization ([#17232](https://github.com/JiRaska/open-bank-oss/issues/17232)) ([619f58b](https://github.com/JiRaska/open-bank-oss/commit/619f58bb7c49fd6a3aaf39d501f66acbc54d0a8e))

## [0.27.3](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.27.2...delegation-service-v0.27.3) (2026-11-24)


### Security

* **mcp-service:** customer propose_payment records a PENDING proposal in the delegation store ([#16864](https://github.com/JiRaska/open-bank-oss/issues/16864)) ([fbd7c36](https://github.com/JiRaska/open-bank-oss/commit/fbd7c36b10e02983ca8100132fa121f80f55ae4b))

## [0.27.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.27.1...delegation-service-v0.27.2) (2026-11-22)


### Security

* **customer-edge:** approve MCP payment proposals in the app with hash-bound SCA ([#16845](https://github.com/JiRaska/open-bank-oss/issues/16845)) ([060aafa](https://github.com/JiRaska/open-bank-oss/commit/060aafa1990aab37fbd35dd9a3397bc1eb902bb0))

## [0.27.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.27.0...delegation-service-v0.27.1) (2026-11-22)


### Security

* **delegation:** proposal store for customer MCP payment proposals (ADR-0383 D6) ([#16853](https://github.com/JiRaska/open-bank-oss/issues/16853)) ([ed2f5ef](https://github.com/JiRaska/open-bank-oss/commit/ed2f5ef690b21f060930061412502526d6c9be36))

## [0.27.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.26.0...delegation-service-v0.27.0) (2026-11-21)


### Features

* **delegation:** MCP client grant resolve endpoint ([#16793](https://github.com/JiRaska/open-bank-oss/issues/16793)) ([a00aba8](https://github.com/JiRaska/open-bank-oss/commit/a00aba8c0e0f0b39e4db69d3f834bcc57097857a))

## [0.26.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.25.2...delegation-service-v0.26.0) (2026-11-17)


### Features

* **delegation:** add MCP_CLIENT grantee class restricted to reads and propose (ADR-0383 D3) ([#16599](https://github.com/JiRaska/open-bank-oss/issues/16599)) ([494ed22](https://github.com/JiRaska/open-bank-oss/commit/494ed222ecdd9c26a2b355f199bd7cb53b9f912c))

## [0.25.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.25.1...delegation-service-v0.25.2) (2026-11-16)


### Bug Fixes

* **delegation,domestic-payment,finrep:** reload outbound mTLS client certificates ([#16413](https://github.com/JiRaska/open-bank-oss/issues/16413)) ([cbd1aeb](https://github.com/JiRaska/open-bank-oss/commit/cbd1aeb831abe581bfd0d317808ca6d49cbf3d11))

## [0.25.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.25.0...delegation-service-v0.25.1) (2026-11-15)


### Bug Fixes

* **delegation:** make the sealed disclosure path reachable, and declare D6 (ADR-0375) ([#16081](https://github.com/JiRaska/open-bank-oss/issues/16081)) ([45354ac](https://github.com/JiRaska/open-bank-oss/commit/45354ac8e1e87398577989aa9fdd74121c95804e))
* **delegation:** stop offering object types that cannot be delivered (ADR-0375 D5a) ([#16115](https://github.com/JiRaska/open-bank-oss/issues/16115)) ([2ba79f0](https://github.com/JiRaska/open-bank-oss/commit/2ba79f0e0b7c9429059207dbf9c087db53bb5484))

## [0.25.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.24.1...delegation-service-v0.25.0) (2026-11-14)


### Features

* **delegation:** settle domestic spend reservations from the payment outcome ([#16124](https://github.com/JiRaska/open-bank-oss/issues/16124)) ([62dd38c](https://github.com/JiRaska/open-bank-oss/commit/62dd38c25fb6a71f8df15e530a63c879871b6d39))

## [0.24.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.24.0...delegation-service-v0.24.1) (2026-11-14)


### Bug Fixes

* **customer-edge:** gate account detail and statement reads on their own capability (ADR-0375 D7) ([#15879](https://github.com/JiRaska/open-bank-oss/issues/15879)) ([747573d](https://github.com/JiRaska/open-bank-oss/commit/747573dc3c8e3b90ca14fa3645bec80b48c846c9))

## [0.24.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.7...delegation-service-v0.24.0) (2026-11-12)


### Features

* **document:** ownership projection for delegated object grants, with ADR-0375 and its D4 gate ([#15824](https://github.com/JiRaska/open-bank-oss/issues/15824)) ([f15f8c1](https://github.com/JiRaska/open-bank-oss/commit/f15f8c133d3afbabd9bc34b65749559c1bc8eaf3))

## [0.23.7](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.6...delegation-service-v0.23.7) (2026-11-12)


### Bug Fixes

* **delegation:** bind approval replay to the frozen payment payload ([#15716](https://github.com/JiRaska/open-bank-oss/issues/15716)) ([ad63d63](https://github.com/JiRaska/open-bank-oss/commit/ad63d6306340cfff8c9be9350bfd6e3c399034f5))

## [0.23.6](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.5...delegation-service-v0.23.6) (2026-11-12)


### Bug Fixes

* **delegation:** require explicit sole authority for offers ([#15639](https://github.com/JiRaska/open-bank-oss/issues/15639)) ([25b2de9](https://github.com/JiRaska/open-bank-oss/commit/25b2de9c4040af4f3b22ac6f988834f894f6cb79))

## [0.23.5](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.4...delegation-service-v0.23.5) (2026-11-06)


### Bug Fixes

* **delegation:** answer 503, not 500, when acting-for cannot be read ([#14773](https://github.com/JiRaska/open-bank-oss/issues/14773)) ([317407f](https://github.com/JiRaska/open-bank-oss/commit/317407fc60fc98b454f6efc80048c2ad32093de5))

## [0.23.4](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.3...delegation-service-v0.23.4) (2026-10-30)


### Bug Fixes

* **delegation:** align owner portfolio OpenAPI path parameter ([#14235](https://github.com/JiRaska/open-bank-oss/issues/14235)) ([c33021d](https://github.com/JiRaska/open-bank-oss/commit/c33021d3a183784d89b104b006496fc7022be9a5))

## [0.23.3](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.2...delegation-service-v0.23.3) (2026-10-19)


### Bug Fixes

* **delegation:** preserve expired signing refusal after sweep ([#13354](https://github.com/JiRaska/open-bank-oss/issues/13354)) ([33afd7b](https://github.com/JiRaska/open-bank-oss/commit/33afd7b72e27dfb0d9aebd8422ee7ba8e6880bfb))

## [0.23.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.1...delegation-service-v0.23.2) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [0.23.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.23.0...delegation-service-v0.23.1) (2026-10-14)


### Security

* **libs-runtime:** send OPA a verified service_account flag (phase 1 of 2) ([#12538](https://github.com/JiRaska/open-bank-oss/issues/12538)) ([3a8493a](https://github.com/JiRaska/open-bank-oss/commit/3a8493a7d8640b0baf252a879c1a908bd19587e2))

## [0.23.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.22.1...delegation-service-v0.23.0) (2026-10-09)


### Features

* **libs:** purge SENT outbox rows fleet-wide with one shared retention job ([#11899](https://github.com/JiRaska/open-bank-oss/issues/11899)) ([b322ed7](https://github.com/JiRaska/open-bank-oss/commit/b322ed7116137ecc8f132dc79cd79444c995bb2f))

## [0.22.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.22.0...delegation-service-v0.22.1) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.22.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.21.0...delegation-service-v0.22.0) (2026-10-02)


### Features

* **account:** project immutable approval group revisions ([#9430](https://github.com/JiRaska/open-bank-oss/issues/9430)) ([e3ce14c](https://github.com/JiRaska/open-bank-oss/commit/e3ce14c1ac20913dffc98494f1921dc07d3ad0e1))

## [0.21.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.20.1...delegation-service-v0.21.0) (2026-09-29)


### Features

* **delegation:** add OTP-gated external disclosure boundary ([#9237](https://github.com/JiRaska/open-bank-oss/issues/9237)) ([b6288a2](https://github.com/JiRaska/open-bank-oss/commit/b6288a2985121121ba5739682db74118f9ba884a))

## [0.20.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.20.0...delegation-service-v0.20.1) (2026-09-29)


### Security

* **agent:** own M2M identities for the reads that still needed ROLE_OPERATOR ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 8) ([#11454](https://github.com/JiRaska/open-bank-oss/issues/11454)) ([9d20502](https://github.com/JiRaska/open-bank-oss/commit/9d205029f5f71b15427134a8e7140201f63ec13d))

## [0.20.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.19.0...delegation-service-v0.20.0) (2026-09-28)


### Features

* **delegation:** bind Idempotency-Key to a request fingerprint ([#10959](https://github.com/JiRaska/open-bank-oss/issues/10959)) ([c03b46b](https://github.com/JiRaska/open-bank-oss/commit/c03b46ba873025ad360f3bda6a724370cd022223))

## [0.19.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.18.0...delegation-service-v0.19.0) (2026-09-27)


### Features

* **libs,delegation:** ADR-0321 resilience-profile gate + first adoption ([#11072](https://github.com/JiRaska/open-bank-oss/issues/11072)) ([3f8b9b4](https://github.com/JiRaska/open-bank-oss/commit/3f8b9b488862bf088717dabaa19208958285f968))

## [0.18.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.17.1...delegation-service-v0.18.0) (2026-09-26)


### Features

* **customer-edge:** business multi-signature for standing orders and SDD mandates ([#10543](https://github.com/JiRaska/open-bank-oss/issues/10543)) ([734e515](https://github.com/JiRaska/open-bank-oss/commit/734e515459cc82666bfbed6d46bdc225eef3bf59))


### Security

* **fleet:** scope OIDC TLS verification=none to %dev in 23 money-path services ([#10869](https://github.com/JiRaska/open-bank-oss/issues/10869)) ([5bfbdb1](https://github.com/JiRaska/open-bank-oss/commit/5bfbdb1f53fdc9a72b2e2812548537d5840fbe68))

## [0.17.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.17.0...delegation-service-v0.17.1) (2026-09-23)


### Security

* **card-issuance:** named machine callers for the RBAC-only reads ([#10486](https://github.com/JiRaska/open-bank-oss/issues/10486) batch 6) ([#10550](https://github.com/JiRaska/open-bank-oss/issues/10550)) ([3b97193](https://github.com/JiRaska/open-bank-oss/commit/3b9719319a1363979555ffb110e1517b14a8ee42))

## [0.17.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.16.0...delegation-service-v0.17.0) (2026-09-19)


### Features

* **delegation:** business payment signing - N-of-M approvals, trusted payees, single-use release ([#10315](https://github.com/JiRaska/open-bank-oss/issues/10315)) ([94da2b7](https://github.com/JiRaska/open-bank-oss/commit/94da2b7a8c62f9da48db60ac6477063b0af40b5b))

## [0.16.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.15.0...delegation-service-v0.16.0) (2026-09-13)


### Features

* **delegation:** add customer recertification workflow ([#9215](https://github.com/JiRaska/open-bank-oss/issues/9215)) ([eb207f0](https://github.com/JiRaska/open-bank-oss/commit/eb207f06ee2367511d3cf99da284a6b2f62ed392))

## [0.15.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.14.0...delegation-service-v0.15.0) (2026-09-13)


### Features

* **delegation:** add managed account portfolios ([#9286](https://github.com/JiRaska/open-bank-oss/issues/9286)) ([7e92be5](https://github.com/JiRaska/open-bank-oss/commit/7e92be54bf327573ad0b5229faa20f646c17dc51))
* **delegation:** enforce organization grant authority ([#9522](https://github.com/JiRaska/open-bank-oss/issues/9522)) ([4f77c79](https://github.com/JiRaska/open-bank-oss/commit/4f77c792d4609251a843082b9ce0c8a09f1ad5ed))
* **delegation:** project approval policy to account ([#9401](https://github.com/JiRaska/open-bank-oss/issues/9401)) ([58e3bbd](https://github.com/JiRaska/open-bank-oss/commit/58e3bbd91b1691ad05a150b53e02a4f0f6fb4df4))


### Bug Fixes

* **delegation:** guard delegation_outbox created_at plausibility at INSERT ([#9399](https://github.com/JiRaska/open-bank-oss/issues/9399)) ([b32ca68](https://github.com/JiRaska/open-bank-oss/commit/b32ca6806cd558c28922b052b4350b4900170f03))
* **delegation:** replay-safe role-preset creation + ADR-0289 natural-key idempotency ([#8351](https://github.com/JiRaska/open-bank-oss/issues/8351)) ([#9049](https://github.com/JiRaska/open-bank-oss/issues/9049)) ([4ee3ed2](https://github.com/JiRaska/open-bank-oss/commit/4ee3ed286a74e4aad7c4b0a70a9e5267a90f6b59))


### Security

* **delegation:** fail closed unsupported exposure ([#9171](https://github.com/JiRaska/open-bank-oss/issues/9171)) ([312cb9f](https://github.com/JiRaska/open-bank-oss/commit/312cb9fdf80e99d0b56bb25e4d342f167debcb46))

## [0.14.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.13.3...delegation-service-v0.14.0) (2026-09-08)


### Features

* **delegation:** add lifecycle approval evidence ([#8310](https://github.com/JiRaska/open-bank-oss/issues/8310)) ([ded789d](https://github.com/JiRaska/open-bank-oss/commit/ded789d3c8fb62b27fbcf4ea45f83c19f6c7876d))
* **notification:** alert grantor on first delegated spend ([#8334](https://github.com/JiRaska/open-bank-oss/issues/8334)) ([24e15de](https://github.com/JiRaska/open-bank-oss/commit/24e15de97237ff29bb888b66c437143f8d69d277))

## [0.13.3](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.13.2...delegation-service-v0.13.3) (2026-09-03)


### Security

* **delegation:** enforce authorization by default, not by manifest ([#8425](https://github.com/JiRaska/open-bank-oss/issues/8425)) ([aae8b58](https://github.com/JiRaska/open-bank-oss/commit/aae8b588418c01bd60d1fbcc6c1ebe6c0e55124e))

## [0.13.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.13.1...delegation-service-v0.13.2) (2026-09-02)


### Security

* **delegation:** publish durable spend reservation state ([#8247](https://github.com/JiRaska/open-bank-oss/issues/8247)) ([a017aab](https://github.com/JiRaska/open-bank-oss/commit/a017aab1111abaf702cc708f9e2a39cec56c9b1c))

## [0.13.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.13.0...delegation-service-v0.13.1) (2026-09-02)


### Security

* **delegation:** make lifecycle transitions monotonic ([#8232](https://github.com/JiRaska/open-bank-oss/issues/8232)) ([da16bee](https://github.com/JiRaska/open-bank-oss/commit/da16beed4acd537dddef4bd6fd070733665bd69d))

## [0.13.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.12.0...delegation-service-v0.13.0) (2026-09-02)


### Features

* **delegation:** preview client grants before SCA ([#8173](https://github.com/JiRaska/open-bank-oss/issues/8173)) ([cb8065c](https://github.com/JiRaska/open-bank-oss/commit/cb8065c425dde53ba02073b938ca908f2f3e7dfc))

## [0.12.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.11.0...delegation-service-v0.12.0) (2026-09-01)


### Features

* **ledger:** declare sourceService on five money-path event producers ([#7716](https://github.com/JiRaska/open-bank-oss/issues/7716)) ([bf489ad](https://github.com/JiRaska/open-bank-oss/commit/bf489ad147f16b461e7a6c3d6f1244f596741a73))

## [0.11.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.10.0...delegation-service-v0.11.0) (2026-08-31)


### Features

* **delegation:** expand role capability catalog ([#7732](https://github.com/JiRaska/open-bank-oss/issues/7732)) ([4fdd0d3](https://github.com/JiRaska/open-bank-oss/commit/4fdd0d3e3c3a3d4b85c37c759300af60600a6cfb))

## [0.10.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.9.0...delegation-service-v0.10.0) (2026-08-31)


### Features

* **delegation:** manage reusable role presets ([#7697](https://github.com/JiRaska/open-bank-oss/issues/7697)) ([c3f21ee](https://github.com/JiRaska/open-bank-oss/commit/c3f21ee63cc482a7ab27e6002967b23654812abe))

## [0.9.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.8.0...delegation-service-v0.9.0) (2026-08-24)


### Features

* **libs:** persist synthetic outbox taint ([#6731](https://github.com/JiRaska/open-bank-oss/issues/6731)) ([f8d165d](https://github.com/JiRaska/open-bank-oss/commit/f8d165dd695cc63ad0181ac97f4303b26c4ded18))

## [0.8.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.7.0...delegation-service-v0.8.0) (2026-08-24)


### Features

* **testing:** enforce synthetic taint REST boundaries ([#6724](https://github.com/JiRaska/open-bank-oss/issues/6724)) ([569c856](https://github.com/JiRaska/open-bank-oss/commit/569c85624aa3d6f1933865ae7ebcb69589d7d60d))

## [0.7.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.6.2...delegation-service-v0.7.0) (2026-08-18)


### Features

* **ci:** isolate provider-pact verification from main-push build (ADR-0250 Phase 2) ([#5462](https://github.com/JiRaska/open-bank-oss/issues/5462)) ([deca231](https://github.com/JiRaska/open-bank-oss/commit/deca23153b0785265e421fa3c86bde64bf80f222))


### Bug Fixes

* **libs-runtime:** switch AbstractOutboxDispatcher.metrics to constructor injection ([#5199](https://github.com/JiRaska/open-bank-oss/issues/5199)) ([1d07563](https://github.com/JiRaska/open-bank-oss/commit/1d075635ef70004e8b9b50475cd97aa31c9beafd)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.6.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.6.1...delegation-service-v0.6.2) (2026-08-17)


### Bug Fixes

* **libs-domain:** read markFailed's persisted status instead of predicting it ([#5203](https://github.com/JiRaska/open-bank-oss/issues/5203)) ([14fae69](https://github.com/JiRaska/open-bank-oss/commit/14fae6995e78bfa47f18aba75a6da056b2f62a7a)), closes [#5128](https://github.com/JiRaska/open-bank-oss/issues/5128)

## [0.6.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.6.0...delegation-service-v0.6.1) (2026-08-16)


### Bug Fixes

* **delegation:** record expiration sweep liveness ([#5034](https://github.com/JiRaska/open-bank-oss/issues/5034)) ([db6e903](https://github.com/JiRaska/open-bank-oss/commit/db6e9039e6ffdd0512dafd806b9ae53400570d3f))

## [0.6.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.5.2...delegation-service-v0.6.0) (2026-08-09)


### Features

* **delegation:** count delegated spend before the money moves ([#4196](https://github.com/JiRaska/open-bank-oss/issues/4196)) ([9d12fa0](https://github.com/JiRaska/open-bank-oss/commit/9d12fa0cd34038cfdd5c20c55d9f3e935d68910d))


### Bug Fixes

* **delegation:** an unpriced check against a priced grant is a denial, not coverage ([#4101](https://github.com/JiRaska/open-bank-oss/issues/4101)) ([3ba3f15](https://github.com/JiRaska/open-bank-oss/commit/3ba3f15e38c635a3f46261ab8c9004986dcfb909))

## [0.5.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.5.1...delegation-service-v0.5.2) (2026-08-07)


### Bug Fixes

* **delegation:** refuse dailyLimit/monthlyLimit — ADR-0232's cumulative ceilings are enforced nowhere ([#3613](https://github.com/JiRaska/open-bank-oss/issues/3613)) ([841d20e](https://github.com/JiRaska/open-bank-oss/commit/841d20e7f6f5e8674a20bdbd08e9488f64365fc6))

## [0.5.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.5.0...delegation-service-v0.5.1) (2026-08-07)


### Bug Fixes

* **delegation:** attach the M2M token to every outbound REST client ([#3937](https://github.com/JiRaska/open-bank-oss/issues/3937)) ([9a7212a](https://github.com/JiRaska/open-bank-oss/commit/9a7212a51196ae39975902b3e7cee670c0e1326b))

## [0.5.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.4.1...delegation-service-v0.5.0) (2026-08-06)


### Features

* **delegation:** snapshot counterparty display names onto a grant ([#3797](https://github.com/JiRaska/open-bank-oss/issues/3797)) ([5bc41f6](https://github.com/JiRaska/open-bank-oss/commit/5bc41f6f4735384fc65388d9a5854a3ce88f4b1d))

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.4.0...delegation-service-v0.4.1) (2026-08-02)


### Bug Fixes

* **delegation:** the SCA pre-check made every customer ceremony impossible ([#3537](https://github.com/JiRaska/open-bank-oss/issues/3537)) ([6261040](https://github.com/JiRaska/open-bank-oss/commit/6261040eff75484f1bc849b298b9939980519acb))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.3.2...delegation-service-v0.4.0) (2026-08-02)


### Features

* **delegation:** announce the authorization mode at boot ([#3440](https://github.com/JiRaska/open-bank-oss/issues/3440)) ([cb27ea0](https://github.com/JiRaska/open-bank-oss/commit/cb27ea0d2fd59396148ccc275008c247b3afb329))

## [0.3.2](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.3.1...delegation-service-v0.3.2) (2026-08-02)


### Bug Fixes

* **delegation:** put the validity window and the ceiling on the events that grant authority ([#3411](https://github.com/JiRaska/open-bank-oss/issues/3411)) ([f75fe6d](https://github.com/JiRaska/open-bank-oss/commit/f75fe6d3af521b10d171c3dd5643829fe91be0c8))

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.3.0...delegation-service-v0.3.1) (2026-08-02)


### Bug Fixes

* **delegation:** runtime-only Dockerfile, matching the [#3392](https://github.com/JiRaska/open-bank-oss/issues/3392) convention ([#3424](https://github.com/JiRaska/open-bank-oss/issues/3424)) ([fbdb1dd](https://github.com/JiRaska/open-bank-oss/commit/fbdb1dd8a56905d07e507a498b2acec288900330))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.2.0...delegation-service-v0.3.0) (2026-08-02)


### Features

* **delegation:** gitops component + ALL_SERVICES entry so delegation-service can deploy ([#3414](https://github.com/JiRaska/open-bank-oss/issues/3414)) ([8992de5](https://github.com/JiRaska/open-bank-oss/commit/8992de5359c598ee9de07f2971dc44b7252d0c1d))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/delegation-service-v0.1.0...delegation-service-v0.2.0) (2026-08-02)


### Features

* **delegation:** delegation-service — customer-to-party access grants (ADR-0232) ([#2971](https://github.com/JiRaska/open-bank-oss/issues/2971)) ([5ce707b](https://github.com/JiRaska/open-bank-oss/commit/5ce707b1c97babddda6b1b7a7df3050d988e2bdf))
