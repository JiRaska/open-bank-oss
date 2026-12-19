#!/bin/sh
# Serves two real HTTP scrapes using the committed script in the pinned image.
set -eu
ROOT=$(CDPATH='' cd -- "$(dirname "$0")/../.." && pwd)
IMAGE=docker.io/clamav/clamav-debian:1.5.5@sha256:e079692100c1c8b4d615dcecf9f198f192193cd384c66575680859823868676a
NAME=openbank-clamav-metrics-test
mkdir -p "$ROOT/tmp/clamav-health/test-bin"
python3 - "$ROOT" <<'PY'
from pathlib import Path
import sys
import yaml
root = Path(sys.argv[1])
data = yaml.safe_load((root / "openbank-infra/gitops/components/party/clamav-health.yaml").read_text())["data"]
(root / "tmp/clamav-health/metrics-server.sh").write_text(data["metrics-server.sh"])
wrapper = root / "tmp/clamav-health/test-bin/nc"
wrapper.write_text('''#!/bin/sh
case " $* " in
  *" -l "*) exec /usr/bin/nc "$@" ;;
esac
printf 'ClamAV 1.5.5/27812/%s\n' "$(date -u)"
''')
wrapper.chmod(0o755)
PY
cleanup() {
  status=$?
  if [ "$status" -ne 0 ]; then
    docker logs "$NAME" 2>&1 || true
    docker top "$NAME" -eo pid,ppid,args 2>&1 || true
  fi
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  return "$status"
}
trap cleanup EXIT INT TERM
cleanup
docker run -d --name "$NAME" --read-only --tmpfs /tmp:rw,nosuid,nodev,size=1m \
  --user 100:101 --entrypoint /bin/sh -p 127.0.0.1::9101 \
  -e PATH=/health/test-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  -v "$ROOT/tmp/clamav-health:/health:ro" "$IMAGE" /health/metrics-server.sh >/dev/null
PORT=$(docker port "$NAME" 9101/tcp | sed 's/.*://')
export PATH="$ROOT/tmp/clamav-health/test-bin:$PATH"
for _ in 1 2 3 4 5; do
  FIRST=$(curl --max-time 5 -fsS "http://127.0.0.1:$PORT/q/metrics" 2>/dev/null || true)
  [ -n "$FIRST" ] && break
  sleep 1
done
SECOND=$(curl --max-time 5 -fsS "http://127.0.0.1:$PORT/q/metrics")
printf 'First scrape:\n%s\nSecond scrape:\n%s\n' "$FIRST" "$SECOND"
printf '%s\n' "$FIRST" | grep -q '^openbank_clamav_signature_fresh 1$'
printf '%s\n' "$SECOND" | grep -q '^openbank_clamav_signature_fresh 1$'
printf '%s\n' "$SECOND" | grep -q '^openbank_clamav_signature_age_seconds [0-9][0-9]*$'
printf 'Two real HTTP scrapes passed with read-only root filesystem.\n'
