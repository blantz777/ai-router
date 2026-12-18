# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 Brian Lantz

# A "standalone query" rewrite step, measured offline: one small-model call per case turns history +
# latest message into a search query (or NONE); the query goes to the router's /api/rag/search, and a
# case passes when a gold document reranks >= 0.7 in the top 5 (or, for no-lookup cases, on NONE).
import json
import re
import sys
import time
import urllib.request
import urllib.parse
SYSTEM = """You turn the user's latest chat message into one standalone search query for a document search.
Rules:
- Use the earlier conversation only to resolve what the latest message refers to (pronouns like it/he/they, "the course", "and 27?"). If the latest message starts a new subject, ignore the earlier conversation.
- Drop instructions about how to answer (read it aloud, speak the response, be brief, format as a table).
- Write the query with the full names and terms technical documentation uses for the subject.
- If the message needs no document lookup (thanks, greetings, weather, writing or changing code, a task to perform), output exactly NONE.
Output only the query or NONE: no quotes, no explanation."""

def transcript(history, keep=3, answer_chars=300):
    turns = history[-2 * keep:]
    lines = []
    for t in turns:
        text = re.sub(r"\*\*Sources:\*\*.*", "", t["content"]).strip()
        if t["role"] == "assistant": text = text[:answer_chars]
        lines.append(f'{"User" if t["role"] == "user" else "Assistant"}: {text}')
    return "\n".join(lines)

def post(url, body, timeout=120):
    req = urllib.request.Request(url, json.dumps(body).encode(), {"Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(req, timeout=timeout))

def ollama(model, system=None):
    def call(user):
        # keep_alive: defiant's Ollama keeps every model forever by default (OLLAMA_KEEP_ALIVE=-1), so a
        # model no role uses there (qwen3.6:35b-mlx, 22 GB) stayed loaded for 3 days after this ran.
        r = post("http://defiant.blantz.net:11434/api/chat", {"model": model, "stream": False, "think": False,
             "keep_alive": "5m",
             "options": {"temperature": 0, "num_predict": 90},
             "messages": [{"role": "system", "content": system or SYSTEM}, {"role": "user", "content": user}]})
        return r["message"]["content"]
    return call

# Onyx/RAGFlow lesson: one call, a standalone question plus other names for the same thing; search all.
MULTI = SYSTEM.replace("Output only the query or NONE: no quotes, no explanation.",
 "Output the standalone query on the first line. Then, only if the subject has other common names or "
 "spellings (an abbreviation, an official product or version name), up to two more lines, each the query "
 "rewritten with those names. Or output exactly NONE. No numbering, quotes or explanation.")

def apple_with(system):
    def call(user):
        # The on-device model's server always streams (SSE): join the content deltas.
        body = {"model": "system", "temperature": 0, "max_tokens": 90,
                "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}]}
        req = urllib.request.Request("http://127.0.0.1:1976/v1/chat/completions", json.dumps(body).encode(),
                                     {"Content-Type": "application/json"})
        text = ""
        for line in urllib.request.urlopen(req, timeout=120).read().decode().splitlines():
            if line.startswith("data:") and line.strip() != "data: [DONE]":
                text += json.loads(line[5:])["choices"][0]["delta"].get("content") or ""
        return text
    return call

apple = apple_with(SYSTEM)

def search(q):
    url = "http://localhost:8080/api/rag/search?" + urllib.parse.urlencode({"q": q, "limit": 20})
    return json.load(urllib.request.urlopen(url, timeout=120))["reranked"] or []

def run(name, call, cases):
    res = []
    for c in cases:
        conv = transcript(c["history"])
        user = (f"Conversation so far:\n{conv}\n\n" if conv else "") + f"Latest message: {c['prompt']}"
        t = time.time(); raw = call(user).strip(); secs = time.time() - t
        lines = [l.strip().strip('"').lstrip("-*0123456789. ").strip() for l in raw.splitlines() if l.strip()][:3]
        q = lines[0] if lines else ""
        none = q.upper().rstrip(".") == "NONE"
        if c["gold"] is None:
            ok, best = none, None
        elif none:
            ok, best = False, None
        else:
            hits = [h for line in lines for h in search(line)[:5]]
            hits.sort(key=lambda h: -h["score"])
            good = [h for h in hits if h["score"] >= 0.7 and any(g.lower() in h["path"].lower() for g in c["gold"])]
            ok, best = bool(good), (round(hits[0]["score"], 2), hits[0]["path"].split("/")[-1][:50]) if hits else None
        res.append({"id": c["id"], "ok": ok, "query": " | ".join(lines), "secs": round(secs, 2), "top": best})
        print(f'{name:8} {c["id"]:22} {"PASS" if ok else "FAIL"} {secs:5.2f}s  {q[:80]!r}  {best}', flush=True)
    return res

import os
cases = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../scripts/followup-eval/cases.json")))
which = sys.argv[1:] or ["qwen4b", "apple"]
out = {}
for w in which:
    call = {"qwen4b": ollama("qwen3.5:4b"), "qwen35b": ollama("qwen3.6:35b-mlx"), "apple": apple,
            "raw": lambda user: user.split("Latest message: ")[-1],
            "qwen4b-multi": ollama("qwen3.5:4b", MULTI), "apple-multi": apple_with(MULTI)}[w]
    call("Latest message: warm up")  # load the model first
    out[w] = run(w, call, cases)
    print(w, "passed", sum(r["ok"] for r in out[w]), "of", len(out[w]),
          "median secs", sorted(r["secs"] for r in out[w])[len(out[w]) // 2], flush=True)
json.dump(out, open("rewrite-" + "-".join(which) + ".json", "w"), indent=1)
