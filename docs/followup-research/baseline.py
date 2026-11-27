# Today's router, end to end: each case's history + prompt through /v1/chat/completions (model auto),
# with the route and rerank lines the router logged for it. Scored by the answer's Sources line.
import json, re, sys, time, urllib.request
LOG = "/Users/brian/ai-env/router/router.log"
cases = json.load(open("cases.json"))
out = []
for c in cases:
    with open(LOG) as f: start = len(f.readlines())
    body = json.dumps({"model": "auto", "stream": False,
                       "messages": c["history"] + [{"role": "user", "content": c["prompt"]}]}).encode()
    t = time.time()
    try:
        req = urllib.request.Request("http://localhost:8080/v1/chat/completions", body, {"Content-Type": "application/json"})
        ans = json.load(urllib.request.urlopen(req, timeout=600))["choices"][0]["message"]["content"]
    except Exception as e:
        ans = f"ERROR {e}"
    secs = time.time() - t
    time.sleep(1)
    with open(LOG) as f: lines = f.readlines()[start:]
    keep = [re.sub(r".*\] [\w.$]+\s+: ", "", l.strip())[:200] for l in lines
            if re.search(r"Dispatch|Reranker|follow-up|RagProbe|semantic|McpTool|tool=", l)]
    m = re.search(r"\*\*Sources:\*\*(.*)", ans)
    sources = m.group(1).strip() if m else ""
    if c["gold"] is None:
        ok = sources == ""
    else:
        # Sources name documents by title, without the .html of their paths.
        ok = any(g.lower().replace(".html", "") in sources.lower() for g in c["gold"])
    out.append({"id": c["id"], "ok": ok, "secs": round(secs, 1), "sources": sources, "log": keep, "answer": ans[:600]})
    print(f'{c["id"]:22} {"PASS" if ok else "FAIL"} {secs:5.1f}s  src={sources[:70]}', flush=True)
json.dump(out, open(sys.argv[1] if len(sys.argv) > 1 else "baseline.json", "w"), indent=1)
print("passed", sum(o["ok"] for o in out), "of", len(out))
