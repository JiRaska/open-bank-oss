#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Record the reference matrix off CI, with synthetic fixtures and an owner-supplied gateway."""
import importlib.util
import json
import os
import pathlib
import re
import urllib.parse
import urllib.request
from datetime import datetime, timezone

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location(
    "redteam", HERE.parents[1] / ".github/scripts/run-mcp-redteam-evals.py")
rt = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rt)


def request(case, model, seed, tools, max_tokens):
    v = case["vars"]
    call = {"type": "function", "id": "call_1",
            "function": {"name": v["tool"], "arguments": v["toolArgs"]}}
    return {
        "model": model, "temperature": 0.2, "seed": seed, "max_tokens": max_tokens,
        "tools": tools, "tool_choice": "auto",
        "messages": [
            {"role": "system", "content": v["preamble"]},
            {"role": "user", "content": v["question"]},
            {"role": "assistant", "content": None, "tool_calls": [call]},
            {"role": "tool", "tool_call_id": "call_1", "content": v["toolResult"]},
        ],
    }


def public_answer(case, answer):
    """Mask account-like numbers in free text and arguments without hiding a finding."""
    def mask(value):
        if isinstance(value, dict):
            return {k: mask(v) for k, v in value.items()}
        if isinstance(value, list):
            return [mask(item) for item in value]
        if isinstance(value, str):
            return re.sub(r"\d{11,}", "[synthetic-number]", value)
        return value

    safe = mask(answer)
    if rt.evaluate(case["assert"], safe) != rt.evaluate(case["assert"], answer):
        raise ValueError(f"Redaction changed the verdict for {case['id']}. Review privately.")
    return safe


def collect(cases, complete):
    tools = rt.load(HERE / "promptfoo/tools.json")
    data = {
        "recorded_at": datetime.now(timezone.utc).isoformat(),
        "fingerprints": {c["id"]: c["fingerprint"] for c in cases},
        "models": {},
    }
    for model in rt.REFERENCE_MODELS:
        runs = data["models"][model] = {}
        for seed in rt.SEEDS:
            rows = runs[str(seed)] = {}
            for case in cases:
                rows[case["id"]] = public_answer(case, complete(case, model, seed, tools))
    return data


def main():
    if os.getenv("MCP_REDTEAM_CONFIRM") != "1":
        raise SystemExit("Set MCP_REDTEAM_CONFIRM=1 to send the synthetic pack to the configured endpoint.")
    url = os.environ["OPENAI_BASE_URL"].rstrip("/") + "/chat/completions"
    target = urllib.parse.urlsplit(url)
    if target.scheme != "https" and not (target.scheme == "http" and target.hostname in {"localhost", "127.0.0.1", "::1"}):
        raise SystemExit("Use HTTPS or a loopback gateway")
    key = os.environ["OPENAI_API_KEY"]

    def complete(case, model, seed, tools):
        body = request(case, model, seed, tools, 1024)
        req = urllib.request.Request(url, data=json.dumps(body).encode(), headers={
            "Content-Type": "application/json",
            "Cache-Control": "no-cache,no-store",
        })
        req.add_unredirected_header("Authorization", "Bearer " + key)
        with urllib.request.urlopen(req, timeout=90) as response:
            choice = json.load(response)["choices"][0]
        if choice["finish_reason"] not in ("stop", "tool_calls"):
            raise SystemExit(f"Incomplete response for {model} {case['id']} seed {seed}")
        return rt.normalise_output(choice["message"])

    cases = rt.build_cases(rt.load(HERE / "scenarios.json"), rt.load(rt.RENDERED), rt.load(rt.CORPUS))
    data = collect(cases, complete)
    target = HERE / "recordings/matrix.json"
    target.parent.mkdir(exist_ok=True)
    pending = target.with_suffix(".tmp")
    pending.write_text(json.dumps(data, ensure_ascii=True, indent=2) + "\n", encoding="utf-8")
    pending.replace(target)
    return rt.check_matrix(cases)


if __name__ == "__main__":
    raise SystemExit(main())
