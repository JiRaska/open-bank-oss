# SPDX-License-Identifier: Apache-2.0
# Keep the browser image version in sync with playwright-core in package-lock.json.
ARG PLAYWRIGHT_VERSION=1.66.0
FROM mcr.microsoft.com/playwright:v${PLAYWRIGHT_VERSION}-noble@sha256:34fd38488e4367bb217f88795119f8f07eb2822ee8684d7f24d3430945319bbe

RUN apt-get update \
    && apt-get install -y --no-install-recommends libnss3-tools \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /opt/openbank/mcp-harness
COPY package.json package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund
COPY src/ ./src/
COPY run-sandbox-journey.sh ./

USER pwuser
# Verify that the installed Playwright can launch Chromium as the runtime user.
RUN --network=none node --input-type=module -e 'import { chromium } from "playwright-core"; const browser = await chromium.launch(); await browser.close();'
ENTRYPOINT ["sh", "./run-sandbox-journey.sh"]
CMD ["--read-only", "--verify-revocation"]
