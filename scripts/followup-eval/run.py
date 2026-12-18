#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

"""The follow-up eval (Ai-router#28): multi-turn cases through the running router, end to end.

Each case sends its history and prompt to /v1/chat/completions (model auto, unstreamed) and is
scored by the answer's Sources line: a case with gold documents passes when one of them is cited,
a case without (thanks, weather, code, a fresh subject the knowledge base lacks) passes when none
is. The router log lines for each case (routing, probe, rewrite, rerank) are kept in the output.

    scripts/followup-eval/run.py [--url http://localhost:8080] [--min 15] [--out results.json]

Exits 1 when fewer than --min cases pass, so it can gate a change (rules alone passed 15 of 20 on
2026-11-26). Run it on the router's host: it reads the router's log. Known limit: "copilot" can't
be answered from its history. (Brainiac answers from the documents cite them too since 2026-11-29.)
"""
import argparse
import json
import os
import re
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
KEEP = re.compile(r"Dispatch|Reranker|follow-up|RagProbe|SemanticRouter|Rewrite|rewrite|tool=")

def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--url", default="http://localhost:8080")
    ap.add_argument("--log", default=os.path.expanduser("~/ai-env/router/router.log"))
    ap.add_argument("--cases", default=os.path.join(HERE, "cases.json"))
    ap.add_argument("--min", type=int, default=15, help="fewest passes for exit 0")
    ap.add_argument("--out", help="write per-case results here (JSON)")
    ap.add_argument("--only", nargs="*", help="run only these case ids")
    a = ap.parse_args()
    cases = json.load(open(a.cases))
    if a.only:
        cases = [c for c in cases if c["id"] in a.only]
    out = []
    for c in cases:
        start = log_size(a.log)
        body = json.dumps({"model": "auto", "stream": False,
                           "messages": c["history"] + [{"role": "user", "content": c["prompt"]}]}).encode()
        t = time.time()
        try:
            req = urllib.request.Request(a.url + "/v1/chat/completions", body,
                                         {"Content-Type": "application/json"})
            ans = json.load(urllib.request.urlopen(req, timeout=600))["choices"][0]["message"]["content"]
        except Exception as e:  # a failed case is a failure, not the end of the run
            ans = f"ERROR {e}"
        secs = time.time() - t
        time.sleep(1)  # let the router finish writing this request's log lines
        m = re.search(r"\*\*Sources:\*\*(.*)", ans)
        sources = m.group(1).strip() if m else ""
        if c["gold"] is None:
            ok = sources == "" and not ans.startswith("ERROR")
        else:
            # Sources name documents by title, without the .html of their paths.
            ok = any(g.lower().replace(".html", "") in sources.lower() for g in c["gold"])
        out.append({"id": c["id"], "kind": c.get("kind"), "ok": ok, "secs": round(secs, 1),
                    "sources": sources, "log": log_lines(a.log, start), "answer": ans[:600]})
        print(f'{c["id"]:22} {"PASS" if ok else "FAIL"} {secs:5.1f}s  src={sources[:70]}', flush=True)
    passed = sum(o["ok"] for o in out)
    if a.out:
        json.dump(out, open(a.out, "w"), indent=1)
    print(f"passed {passed} of {len(out)} (minimum {a.min})")
    return 0 if passed >= a.min or a.only else 1

def log_size(path):
    try:
        return os.path.getsize(path)
    except OSError:
        return 0

def log_lines(path, start):
    try:
        with open(path, "rb") as f:
            f.seek(start)
            text = f.read().decode("utf-8", "replace")
    except OSError:
        return []
    return [re.sub(r".*\] [\w.$]+\s+: ", "", l.strip())[:200] for l in text.splitlines() if KEEP.search(l)]

if __name__ == "__main__":
    sys.exit(main())
