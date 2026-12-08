# Changelog

## [0.4.3](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.4.2...ap2-service-v0.4.3) (2026-12-08)


### Bug Fixes

* **fleet:** apply trace sampling ratios (batch 3 of 19) ([#18394](https://github.com/JiRaska/open-bank-oss/issues/18394)) ([075f439](https://github.com/JiRaska/open-bank-oss/commit/075f439649b40bd3f26b4aa8c82c5ef95fa58ee5))

## [0.4.2](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.4.1...ap2-service-v0.4.2) (2026-10-13)


### Security

* **ap2:** authenticate /ap2 by bearer only on the mTLS listener ([#12535](https://github.com/JiRaska/open-bank-oss/issues/12535)) ([a941340](https://github.com/JiRaska/open-bank-oss/commit/a94134035ce83c2d5ad6c841fda95f66e934af62))

## [0.4.1](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.4.0...ap2-service-v0.4.1) (2026-10-04)


### Bug Fixes

* **docs:** keep every runnable service documentation current ([#11989](https://github.com/JiRaska/open-bank-oss/issues/11989)) ([88b6e08](https://github.com/JiRaska/open-bank-oss/commit/88b6e087386cd885badf22f75cc4694faa0f30bd))

## [0.4.0](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.3.1...ap2-service-v0.4.0) (2026-10-02)


### Features

* **ap2:** add private-CA mTLS listener on 8443 ([#11720](https://github.com/JiRaska/open-bank-oss/issues/11720)) ([cb0ceeb](https://github.com/JiRaska/open-bank-oss/commit/cb0ceebdcc79e008cde73212aa12c2184310f91f)), closes [#8884](https://github.com/JiRaska/open-bank-oss/issues/8884)

## [0.3.1](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.3.0...ap2-service-v0.3.1) (2026-08-02)


### Bug Fixes

* **infra:** make the per-service Dockerfiles honest, and keep them that way ([#3392](https://github.com/JiRaska/open-bank-oss/issues/3392)) ([21f2ff4](https://github.com/JiRaska/open-bank-oss/commit/21f2ff497fffb782162a5f8333ac6fff97d6c171)), closes [#3016](https://github.com/JiRaska/open-bank-oss/issues/3016)

## [0.3.0](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.2.1...ap2-service-v0.3.0) (2026-07-25)


### Features

* **ap2:** instrument mandate verdicts, signature stages and PDP decisions ([#2282](https://github.com/JiRaska/open-bank-oss/issues/2282)) ([56c13a0](https://github.com/JiRaska/open-bank-oss/commit/56c13a0c9c89b1e73304b346fda678c4c44311a4)), closes [#2255](https://github.com/JiRaska/open-bank-oss/issues/2255)

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.2.0...ap2-service-v0.2.1) (2026-07-25)


### Bug Fixes

* **ap2:** demo uses agent:ap2-anonymous so the OPA charter matches ([#1923](https://github.com/JiRaska/open-bank-oss/issues/1923)) ([#2172](https://github.com/JiRaska/open-bank-oss/issues/2172)) ([a8e5032](https://github.com/JiRaska/open-bank-oss/commit/a8e5032ac7bb63009c0495c31bc54c01eed7b940))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/ap2-service-v0.1.0...ap2-service-v0.2.0) (2026-07-24)


### Features

* **ap2:** bank-side AP2 mandate verifier phase 1 + promotion ADR-0193 ([#1923](https://github.com/JiRaska/open-bank-oss/issues/1923)) ([#2124](https://github.com/JiRaska/open-bank-oss/issues/2124)) ([b0b827e](https://github.com/JiRaska/open-bank-oss/commit/b0b827eb32d99f3cf5fe9e43207482f1b1ccb7b7))
