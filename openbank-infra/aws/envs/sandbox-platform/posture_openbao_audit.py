"""Publish only the outcome of an authenticated OpenBao audit-device inventory."""
import json
import ssl
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

BAO = "https://openbao-active.vault.svc:8200"
ACCOUNT = Path("/var/run/secrets/kubernetes.io/serviceaccount")


def request(url, ca, method="GET", headers=None, body=None):
    req = urllib.request.Request(
        url, data=None if body is None else json.dumps(body).encode(), method=method, headers=headers or {},
    )
    # Refuse redirects rather than forwarding credentials to a different endpoint.
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            return None

    opener = urllib.request.build_opener(
        NoRedirect(), urllib.request.HTTPSHandler(context=ssl.create_default_context(cafile=str(ca))),
    )
    with opener.open(req, timeout=15) as response:
        return json.load(response)


def evaluate(call=request):
    ca = "/openbao-ca/ca.crt"
    login = call(BAO + "/v1/auth/kubernetes/login", ca, "POST", {"Content-Type": "application/json"},
                 {"role": "posture-audit-reader", "jwt": (ACCOUNT / "token").read_text().strip()})
    token = login["auth"]["client_token"]
    if not isinstance(token, str) or not token:
        raise ValueError("missing token")
    reply = call(BAO + "/v1/sys/audit", ca, headers={"X-Vault-Token": token})
    if not isinstance(reply, dict):
        raise ValueError("unexpected audit response")
    devices = reply.get("data", reply)
    if not isinstance(devices, dict) or any(
        not isinstance(device, dict) or not isinstance(device.get("type"), str)
        for device in devices.values()
    ):
        raise ValueError("unexpected audit device response")
    return "pass" if devices else "fail"


def main():
    try:
        try:
            status = evaluate()
        except (OSError, KeyError, TypeError, ValueError):
            status = "unknown"
        evidence = {"status": status, "observedAt": datetime.now(timezone.utc).isoformat()}
        request(
            "https://kubernetes.default.svc/api/v1/namespaces/sandbox-posture/configmaps/openbao-audit-evidence",
            ACCOUNT / "ca.crt", "PATCH",
            {"Authorization": "Bearer " + (ACCOUNT / "token").read_text().strip(),
             "Content-Type": "application/merge-patch+json"},
            {"data": {"audit.json": json.dumps(evidence)}},
        )
    except (OSError, KeyError, TypeError, ValueError):
        print("OpenBao audit evidence could not be published")
        return 1
    print(f"OpenBao audit inventory: {status}")
    return 0 if status == "pass" else 1


if __name__ == "__main__":
    raise SystemExit(main())
