#!/usr/bin/env bash
# Copyright 2026 Sriram (Sriram-Codes-SW)
#
# This file is part of Doorprints.
#
# Doorprints is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
# Public License as published by the Free Software Foundation, version 3 of the License.
#
# Doorprints is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
# details.
#
# You should have received a copy of the GNU Affero General Public License along with Doorprints (the file LICENSE;
# the file NOTICE has additional permissions under section 7). If not, see <https://www.gnu.org/licenses/>.
#
# SPDX-License-Identifier: AGPL-3.0-only

# The release security gate's API scan (S4b-SEC-1, docs/06 TC-S-04): starts the backend image and its database on a
# private Docker network, then runs OWASP ZAP's API scan (passive and active) against every path of the API's OpenAPI
# description, with the API key, so the scan reaches the code behind the key filter. Used by the `image` job of
# .github/workflows/backend.yml; runs the same on a developer machine with Docker.
#
# Usage: api-scan.sh <api image> <db image> <openapi.json> <output dir>
# Fails (exit 1) on any High-risk alert, or when the API does not start; Medium and Low alerts are listed and kept in
# the report (<out>/zap.html, <out>/zap.json) without failing. Everything it starts is removed on exit.
set -euo pipefail

if [ "$#" -ne 4 ]; then
  echo "usage: $0 <api image> <db image> <openapi.json> <output dir>" >&2
  exit 2
fi
api_image=$1
db_image=$2
spec=$3
out=$4
# ZAP 2.17.0, pinned by digest (the `stable` tag on 2026-09-29).
zap_image=ghcr.io/zaproxy/zaproxy:2.17.0@sha256:781a2bdaea47324e7bab583e2263f21d257b0aee61ed51521a5be45f5f5081ef
net=doorprints-scan-$$
# A throwaway key for this run only (never printed): the scan sends it on every request.
key=$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')

[ -s "$spec" ] || { echo "::error::no OpenAPI description at $spec"; exit 2; }
mkdir -p "$out"
cp "$spec" "$out/openapi.json"
# ZAP runs as its own user (uid 1000) and writes its reports here.
chmod 777 "$out"

cleanup() {
  docker rm -f "$net-proxy" "$net-api" "$net-db" >/dev/null 2>&1 || true
  docker network rm "$net" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker network create "$net" >/dev/null
docker run -d --name "$net-db" --network "$net" --network-alias db \
  -e POSTGRES_DB=doorprints -e POSTGRES_USER=doorprints -e POSTGRES_PASSWORD=doorprints "$db_image" >/dev/null
for _ in $(seq 1 60); do
  docker exec "$net-db" pg_isready -h 127.0.0.1 -U doorprints -d doorprints >/dev/null 2>&1 && break
  sleep 2
done

# As a deployment runs it (docs/07 section 7), with AI and MCP off; the database is thrown away afterwards, so the
# active scan may write and delete freely. The per-client rate limit is lifted for the scan only: its thousands of
# requests would otherwise get 429s, which ZAP reads as answers to its payloads (the first run's "SQL injection"
# alerts were all 429s). The pairing limit (the calls that need no key: /api/pair/**, owner sign-in) is lifted for the
# same reason: a 429 from /api/pair/redeem was read as a "SQL injection" on 2026-09-29. The limits have their own tests
# (common/TokenBucketRateLimiterTest, config/ApiKeyFilterTest, device/PairingRateLimitFilterTest).
# The caps on open pairing requests (50 in all, 5 per client address; a start over a cap is a 429) are lifted for the same
# reason: after 5 starts from the scanner's one address /api/pair/start answered 429 and ZAP read the difference between
# its boolean payloads as a "SQL injection" on deviceName (a bind parameter; S4b-BL-191). The caps have their own tests
# (device/PairingAdmissionTest, device/PairingFloodIntegrationTest), which run with the defaults.
docker run -d --name "$net-api" --network "$net" --network-alias api-real \
  -e DB_URL=jdbc:postgresql://db:5432/doorprints -e DB_USER=doorprints -e DB_PASSWORD=doorprints \
  -e APP_API_KEY="$key" -e APP_AI_ENABLED=false -e APP_MCP_ENABLED=false \
  -e RATE_LIMIT_PER_MINUTE=1000000 -e RATE_LIMIT_BURST=1000000 \
  -e PAIRING_RATE_LIMIT_PER_MINUTE=1000000 -e PAIRING_RATE_LIMIT_BURST=1000000 \
  -e PAIRING_MAX_OPEN=1000000 -e PAIRING_MAX_PER_SOURCE=1000000 "$api_image" >/dev/null
up=0
for _ in $(seq 1 90); do
  if docker exec "$net-db" bash -c 'exec 3<>/dev/tcp/api-real/8080 && printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3 && grep -q "\"UP\"" <&3' 2>/dev/null; then
    up=1
    break
  fi
  sleep 2
done
if [ "$up" != 1 ]; then
  echo "::error::the API did not become healthy"
  docker logs "$net-api" 2>&1 | tail -80
  exit 1
fi
echo "API up; scanning."

# Pull the scanner first, with retries: a dropped connection to ghcr.io's blob store ("connection reset by peer") once
# failed a whole run before the scan started (PR 83, 2026-09-30). `docker run` below then finds the image locally.
pulled=0
for attempt in 1 2 3 4; do
  if docker pull "$zap_image" >/dev/null 2>&1; then
    pulled=1
    break
  fi
  echo "::warning::pulling the ZAP image failed (attempt $attempt of 4)"
  sleep $((attempt * 10))
done
if [ "$pulled" != 1 ]; then
  echo "::error::could not pull the ZAP image after 4 attempts"
  exit 1
fi

# The scan reaches the API through a pass-through proxy (zap-trace-proxy.py) that logs the status and the start of the
# answer of every PUT /api/records/** to $out/trace.log, which is printed when ZAP reports rule 40018 (below). It changes
# nothing in the requests or the answers.
cp "$(dirname "$0")/zap-trace-proxy.py" "$out/zap-trace-proxy.py"
docker run -d --name "$net-proxy" --network "$net" --network-alias api --entrypoint python3 \
  -v "$(cd "$out" && pwd):/zap/wrk:rw" "$zap_image" /zap/wrk/zap-trace-proxy.py api-real:8080 /zap/wrk/trace.log >/dev/null
for _ in $(seq 1 20); do
  docker exec "$net-db" bash -c 'exec 3<>/dev/tcp/api/8080 && printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3 && grep -q "\"UP\"" <&3' 2>/dev/null && break
  sleep 1
done

# -O: the description names the test's random localhost port; scan the container instead. -I: warnings alone do not
# fail the run here (the High check below decides). -T: at most 10 minutes of active scan. The replacer adds the key
# to every request.
# One automatic retry, only when ZAP wrote no report at all (S4b-BL-189: "ZAP wrote no report (exit 3)" failed #202 once and
# passed unchanged on the re-run). A run that wrote a report is never repeated, so a High alert cannot be retried away.
set +e
for attempt in 1 2; do
  rm -f "$out/zap.json" "$out/zap.html"
  docker run --rm --network "$net" -v "$(cd "$out" && pwd):/zap/wrk:rw" "$zap_image" \
    zap-api-scan.py -t openapi.json -f openapi -O http://api:8080 -I -T 10 \
    -J zap.json -r zap.html \
    -z "-config replacer.full_list(0).description=apikey -config replacer.full_list(0).enabled=true \
-config replacer.full_list(0).matchtype=REQ_HEADER -config replacer.full_list(0).matchstr=X-API-Key \
-config replacer.full_list(0).regex=false -config replacer.full_list(0).replacement=$key"
  zap_status=$?
  [ -s "$out/zap.json" ] && break
  [ "$attempt" = 1 ] && echo "::warning::ZAP wrote no report (exit $zap_status); running the scan once more (S4b-BL-189)"
done
set -e
if [ ! -s "$out/zap.json" ]; then
  echo "::error::ZAP wrote no report (exit $zap_status), twice"
  docker logs "$net-api" 2>&1 | tail -40
  exit 1
fi

# Diagnostics only (never changes the verdict): when ZAP reported a SQL injection (rule 40018), replay its boolean pairs on
# PUT /api/records/{type}/{id} from inside the network and print the status and the first 300 characters of each answer,
# so the job log shows whether the two answers really differ and why (the report holds no response bodies). The key
# goes in through the environment and is never printed. The database is the scan's throwaway one.
if grep -q '"pluginid": *"40018"' "$out/zap.json"; then
  echo "::group::what the API answered to the boolean payloads on PUT /api/records (from the proxy's trace.log)"
  grep -E "1%3D1|1%3D2|1=1|1=2" "$out/trace.log" 2>/dev/null | cut -c1-700 | head -80 || true
  echo "::endgroup::"
  echo "::group::replay of the SQL injection pairs on PUT /api/records (diagnostic)"
  docker run --rm --network "$net" -e KEY="$key" --entrypoint python3 "$zap_image" -c '
import os, urllib.request, urllib.parse
key = os.environ["KEY"]
def send(path, body, ctype="application/json"):
    req = urllib.request.Request("http://api:8080" + path, data=body.encode(), method="PUT",
                                 headers={"X-API-Key": key, "Content-Type": ctype})
    try:
        r = urllib.request.urlopen(req, timeout=20)
        status, text = r.status, r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        status, text = e.code, e.read().decode("utf-8", "replace")
    print(f"PUT {path} body={body[:40]!r} -> {status} {text[:300]!r}")
    return status, text
for v in ["John Doe AND 1=1", "John Doe OR 1=1", "John Doe AND 1=2", "John Doe\x27 AND \x271\x27=\x271\x27 --", "John Doe\x27 AND \x271\x27=\x272\x27 --"]:
    q = urllib.parse.quote(v, safe="")
    send("/api/records/type/" + q, "{}")
    send("/api/records/" + q + "/id", "{}")
    send("/api/records/type/id", "{\"type\":\"type\",\"id\":\"id\",\"updatedAt\":\"2026-01-01T00:00:00Z\",\"deleted\":false,\"payload\":\"" + v.replace("\x27", "\\u0027") + "\"}")
' 2>&1 | cut -c1-700 || true
  echo "::endgroup::"
fi

# The threshold (docs/06 section 11): no High-risk alert. Medium and lower are listed for the release review.
python3 - "$out/zap.json" <<'PY'
import json, sys
report = json.load(open(sys.argv[1]))
alerts = [a for site in report.get("site", []) for a in site.get("alerts", [])]
risk = {"3": "High", "2": "Medium", "1": "Low", "0": "Informational"}
high = 0


def clip(value, n=300):
    text = " ".join(str(value if value is not None else "").split())
    return text[:n] + ("..." if len(text) > n else "")


def evidence(a):
    """Prints what ZAP saw for a High alert, so a false positive can be told from a real one in the job log. Request
    headers are not printed (they carry this run's throwaway key); each value is cut to 300 characters."""
    print(f"::group::evidence for {a.get('name')} (rule {a.get('pluginid')})")
    for inst in a.get("instances", []):
        for field in ("uri", "method", "param", "attack", "evidence"):
            print(f"  {field}: {clip(inst.get(field))}")
        print(f"  otherinfo: {clip(inst.get('otherinfo'), 1200)}")
        for field in ("requestbody", "responseheader", "responsebody"):
            if inst.get(field):
                print(f"  {field}: {clip(inst.get(field))}")
        for field in ("status", "statuscode", "response-status"):
            if inst.get(field):
                print(f"  {field}: {inst.get(field)}")
        print("  ---")
    print("::endgroup::")

for a in sorted(alerts, key=lambda a: -int(a.get("riskcode", "0"))):
    level = risk.get(a.get("riskcode", "0"), "?")
    print(f"{level:13} {a.get('pluginid', '?'):>6}  {a.get('name', '?')}  ({len(a.get('instances', []))} instances)")
    if a.get("riskcode") == "3":
        high += 1
        print(f"::error::ZAP High-risk alert: {a.get('name')} (rule {a.get('pluginid')})")
        evidence(a)
print(f"{len(alerts)} alert types, {high} High.")
sys.exit(1 if high else 0)
PY
