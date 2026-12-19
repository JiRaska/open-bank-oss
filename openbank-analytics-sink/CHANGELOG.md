# Changelog

## [0.2.2](https://github.com/JiRaska/open-bank-oss/compare/analytics-sink-v0.2.1...analytics-sink-v0.2.2) (2026-12-19)


### Bug Fixes

* **analytics-sink:** keep signed evidence bytes out of analytics events ([#19414](https://github.com/JiRaska/open-bank-oss/issues/19414)) ([3fed88e](https://github.com/JiRaska/open-bank-oss/commit/3fed88e2bffc5bd2b34875a5bb0a01f17cc7c6f7))

## [0.2.1](https://github.com/JiRaska/open-bank-oss/compare/analytics-sink-v0.2.0...analytics-sink-v0.2.1) (2026-12-19)


### Bug Fixes

* **analytics-sink:** keep the sink ready during replays and park original record bytes ([#19307](https://github.com/JiRaska/open-bank-oss/issues/19307)) ([66c3e6a](https://github.com/JiRaska/open-bank-oss/commit/66c3e6acd5e266790dbd6af8b49c75ffa178be8e))

## [0.2.0](https://github.com/JiRaska/open-bank-oss/compare/analytics-sink-v0.1.0...analytics-sink-v0.2.0) (2026-12-16)


### Features

* **analytics-sink:** consume customer MCP warehouse history ([#18438](https://github.com/JiRaska/open-bank-oss/issues/18438)) ([e04451d](https://github.com/JiRaska/open-bank-oss/commit/e04451dad67918afa29da0885d38d89667ccaf91))
* **transaction:** clear inter-branch payments through Ledger branch books ([#17055](https://github.com/JiRaska/open-bank-oss/issues/17055)) ([51d7f28](https://github.com/JiRaska/open-bank-oss/commit/51d7f28236e54cc184032fd35d503a4a2871c867))


### Bug Fixes

* **analytics-sink:** derive a deterministic event id when the body carries none ([#18760](https://github.com/JiRaska/open-bank-oss/issues/18760)) ([3692364](https://github.com/JiRaska/open-bank-oss/commit/3692364fb1b2dbc9f882841d18bde2abf17aafaf))
* **analytics-sink:** register release evidence ([#19062](https://github.com/JiRaska/open-bank-oss/issues/19062)) ([30dfbf7](https://github.com/JiRaska/open-bank-oss/commit/30dfbf716fd04077e7a4259336d3f85e27d757c3))
* **infra:** preserve final warehouse views during schema replay ([#18396](https://github.com/JiRaska/open-bank-oss/issues/18396)) ([4d21793](https://github.com/JiRaska/open-bank-oss/commit/4d21793d22de935cf366fd7701616124f47b975f))
