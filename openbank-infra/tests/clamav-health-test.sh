#!/bin/sh
# Runs the committed health script in the pinned image with controlled clamd replies.
set -eu
ROOT=$(CDPATH='' cd -- "$(dirname "$0")/../.." && pwd)
IMAGE=docker.io/clamav/clamav-debian:1.5.5@sha256:e079692100c1c8b4d615dcecf9f198f192193cd384c66575680859823868676a
mkdir -p "$ROOT/tmp/clamav-health"
python3 - "$ROOT" <<'PY'
from pathlib import Path
import sys
import yaml
root = Path(sys.argv[1])
data = yaml.safe_load((root / "openbank-infra/gitops/components/party/clamav-health.yaml").read_text())["data"]
for name, script in data.items():
    (root / "tmp/clamav-health" / name).write_text(script)
PY
docker run --rm --entrypoint /bin/sh \
  -v "$ROOT/tmp/clamav-health:/health:ro" "$IMAGE" -c '
    mkdir /tmp/test-bin
    printf "%s\n" "#!/bin/sh" \
      "case \"\$MODE\" in" \
      "healthy) printf \"ClamAV 1.5.5/27812/\$(date -u)\\n\" ;;" \
      "stale) printf \"ClamAV 1.5.5/27812/Mon Jan 1 00:00:00 2024\\n\" ;;" \
      "future) printf \"ClamAV 1.5.5/27812/Mon Jan 1 00:00:00 2099\\n\" ;;" \
      "invalid) printf \"garbage\\n\" ;;" \
      "esac" > /tmp/test-bin/nc
    chmod +x /tmp/test-bin/nc
    export PATH=/tmp/test-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
    MODE=healthy sh /health/signature-health.sh
    ! MODE=stale sh /health/signature-health.sh
    ! MODE=future sh /health/signature-health.sh
    ! MODE=invalid sh /health/signature-health.sh
  '
