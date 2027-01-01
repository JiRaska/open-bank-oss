#!/bin/sh
# Runs clamd from the pinned image with the committed clamd.conf and proves that encrypted and
# limit-exceeding content is reported instead of answered OK. Pass --image-defaults to see it fail.
set -eu
ROOT=$(CDPATH='' cd -- "$(dirname "$0")/../.." && pwd)
# CLAMAV_IMAGE overrides the public default, e.g. with the deployed mirror reference from clamav.yaml.
IMAGE=${CLAMAV_IMAGE:-docker.io/clamav/clamav-debian:1.5.5@sha256:e079692100c1c8b4d615dcecf9f198f192193cd384c66575680859823868676a}
WORK="$ROOT/tmp/clamav-limits"
mkdir -p "$WORK"
python3 - "$ROOT" "$WORK" <<'PY'
from pathlib import Path
import sys
import zlib
import yaml

root, work = Path(sys.argv[1]), Path(sys.argv[2])
manifest = root / "openbank-infra/gitops/components/party/clamav.yaml"
(work / "clamd.conf").write_text(next(
    doc["data"]["clamd.conf"] for doc in yaml.safe_load_all(manifest.read_text())
    if doc["kind"] == "ConfigMap" and doc["metadata"]["name"] == "clamav-clamd"
))


def pdf(name, extra, trailer=b""):
    objects = [b"<< /Type /Catalog /Pages 2 0 R >>", b"<< /Type /Pages /Kids [] /Count 0 >>", *extra]
    body, offsets = b"%PDF-1.4\n", []
    for number, obj in enumerate(objects, 1):
        offsets.append(len(body))
        body += b"%d 0 obj\n" % number + obj + b"\nendobj\n"
    size, xref = len(objects) + 1, len(body)
    body += b"xref\n0 %d\n0000000000 65535 f \n" % size
    body += b"".join(b"%010d 00000 n \n" % offset for offset in offsets)
    body += b"trailer\n<< /Size %d /Root 1 0 R %s>>\nstartxref\n%d\n%%%%EOF\n" % (size, trailer, xref)
    (work / name).write_bytes(body)


def stream(mib):
    data = zlib.compress(bytes(mib * 1024 * 1024), 9)
    return b"<< /Length %d /Filter /FlateDecode >>\nstream\n" % len(data) + data + b"\nendstream"


# An A4 page bitmap at 300 dpi is about 26 MiB once inflated: an ordinary scan must stay OK.
pdf("page.pdf", [stream(26)])
# Both files are a fraction of the 10 MiB upload cap.
pdf("large-stream.pdf", [stream(80)])
pdf("large-total.pdf", [stream(50)] * 4)
identifier = b"<" + b"33" * 16 + b">"
pdf(
    "encrypted.pdf",
    [b"<< /Filter /Standard /V 2 /R 3 /Length 128 /P -4 /O <" + b"11" * 32 + b"> /U <" + b"22" * 32 + b"> >>"],
    b"/Encrypt 3 0 R /ID [" + identifier + identifier + b"] ",
)
PY
CONF=/work/clamd.conf
if [ "${1:-}" = "--image-defaults" ]; then CONF=/etc/clamav/clamd.conf; fi
docker run --rm --entrypoint /bin/sh -e CONF="$CONF" -v "$WORK:/work:ro" "$IMAGE" -c '
    set -eu
    clamd -c "$CONF" >/dev/null
    for _ in $(seq 180); do clamdscan -c "$CONF" --ping 1 >/dev/null 2>&1 && break; sleep 1; done
    check() {
      reply=$(clamdscan -c "$CONF" --stream --no-summary "/work/$1" || true)
      echo "$reply"
      case "$reply" in *"$2"*) ;; *) echo "FAIL: $1 expected $2"; exit 1 ;; esac
    }
    check page.pdf ": OK"
    check encrypted.pdf "Heuristics.Encrypted.PDF"
    check large-stream.pdf "Heuristics.Limits.Exceeded.MaxFileSize"
    check large-total.pdf "Heuristics.Limits.Exceeded.MaxScanSize"
  '
