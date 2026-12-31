# Changelog

## [1.1.1](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v1.1.0...communication-service-v1.1.1) (2026-12-30)


### Bug Fixes

* **admin-ui:** recover draft submission after session expiry ([#20768](https://github.com/JiRaska/open-bank-oss/issues/20768)) ([5b26831](https://github.com/JiRaska/open-bank-oss/commit/5b26831653fa96930c1055d678c9d7f29e8efd03))

## [1.1.0](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v1.0.1...communication-service-v1.1.0) (2026-12-01)


### Features

* **communication:** migrate compatible errors to kernel ([#17712](https://github.com/JiRaska/open-bank-oss/issues/17712)) ([66cb4ca](https://github.com/JiRaska/open-bank-oss/commit/66cb4caf84dd64f170f6abf8e20c80406afc3ae8))

## [1.0.1](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v1.0.0...communication-service-v1.0.1) (2026-10-14)


### Bug Fixes

* audit follow-ups 4-12 — live rules.yaml reads, timeout/pool gates, ADR staleness gate, coverage floors ([#12773](https://github.com/JiRaska/open-bank-oss/issues/12773)) ([09377e6](https://github.com/JiRaska/open-bank-oss/commit/09377e6fe51a06df94b5ad8040c5cc1478c3d416))

## [1.0.0](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v0.3.0...communication-service-v1.0.0) (2026-10-12)


### ⚠ BREAKING CHANGES

* **communication:** Style writes now use /api/v2/personas and require basePublishedVersion. The v1 published-style read remains available.

### Bug Fixes

* **communication:** reject stale style publication ([#12294](https://github.com/JiRaska/open-bank-oss/issues/12294)) ([aea8ae9](https://github.com/JiRaska/open-bank-oss/commit/aea8ae95b291dcf7548f82b5482839b5747430da))

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v0.2.3...communication-service-v0.3.0) (2026-10-08)


### Features

* **communication:** publish editable app copy catalog ([#12276](https://github.com/JiRaska/open-bank-oss/issues/12276)) ([93a6479](https://github.com/JiRaska/open-bank-oss/commit/93a6479d28b56c57efb381b3f550e5c10aa92958))

## [0.2.3](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v0.2.2...communication-service-v0.2.3) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.2.2](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v0.2.1...communication-service-v0.2.2) (2026-09-29)


### Security

* **fleet:** scope OIDC TLS verification=none to %dev and gate it ([#10870](https://github.com/JiRaska/open-bank-oss/issues/10870)) ([cf7aa55](https://github.com/JiRaska/open-bank-oss/commit/cf7aa5528809917ccb7e4a94d80f25b2d136c7b4))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v0.2.0...communication-service-v0.2.1) (2026-09-27)


### Bug Fixes

* **libs:** resolve checker identity after the approval null-body check ([#11047](https://github.com/JiRaska/open-bank-oss/issues/11047)) ([a2840ad](https://github.com/JiRaska/open-bank-oss/commit/a2840ad8c1f5e7c6083e66468f8e3b365240a38f))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/communication-service-v0.1.0...communication-service-v0.2.0) (2026-09-13)


### Features

* **admin-ui:** ADR-0285 D6/D7 style editor + checker workbench ([#9173](https://github.com/JiRaska/open-bank-oss/issues/9173)) ([cee22bc](https://github.com/JiRaska/open-bank-oss/commit/cee22bcb2301725ef47375dae721d5f109e60660))
* **communication:** ADR-0285 D4 golden-set domain model (CRUD only, no replay gate) ([#9633](https://github.com/JiRaska/open-bank-oss/issues/9633)) ([e993141](https://github.com/JiRaska/open-bank-oss/commit/e993141be7efed64805ad9fe7add154c24ed85ba))
* **communication:** ADR-0285 D4 golden-set scorer (pure, no LLM call) ([#9722](https://github.com/JiRaska/open-bank-oss/issues/9722)) ([27bd816](https://github.com/JiRaska/open-bank-oss/commit/27bd816041736be594d40942f30d935eaa188276))
* **communication:** ADR-0285 phase 3 — playbook layer (call scripts, approved answers) ([#9602](https://github.com/JiRaska/open-bank-oss/issues/9602)) ([0918d0f](https://github.com/JiRaska/open-bank-oss/commit/0918d0fd9ac941306aa0c4762ef81d9885de6aeb))
