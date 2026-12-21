#!/usr/bin/env python3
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

# Diagnostic proxy for backend/ci/api-scan.sh (not part of the API, not shipped): sits in front of the API on the scan's
# private network, forwards every request unchanged and, for PUT /api/records/**, appends one line per request to the log
# file (path as sent, first 120 bytes of the request body, status, content type, length and the first 300 characters of the
# answer). It exists to show, in the job log, the exact answers ZAP compared when it reported rule 40018 (the JSON report
# holds no responses). The API key is never logged. Usage: zap-trace-proxy.py <upstream host:port> <log file>
import http.client, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

upstream, logfile = sys.argv[1], sys.argv[2]
lock = threading.Lock()
HOP = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailers", "transfer-encoding", "upgrade", "content-length"}


class Proxy(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def forward(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP}
        conn = http.client.HTTPConnection(upstream, timeout=60)
        conn.request(self.command, self.path, body=body or None, headers=headers)
        r = conn.getresponse()
        data = r.read()
        self.send_response(r.status)
        for k, v in r.getheaders():
            if k.lower() not in HOP:
                self.send_header(k, v)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)
        if self.command == "PUT" and self.path.startswith("/api/records/"):
            line = "%s %s body=%r -> %d %s len=%d %r" % (self.command, self.path, body[:120], r.status,
                                                         r.getheader("Content-Type"), len(data), data[:300])
            with lock, open(logfile, "a") as f:
                f.write(line.replace("\n", " ") + "\n")
        conn.close()

    do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = do_HEAD = do_OPTIONS = forward

    def log_message(self, *args):
        pass


ThreadingHTTPServer(("0.0.0.0", 8080), Proxy).serve_forever()
