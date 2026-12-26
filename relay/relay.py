#!/usr/bin/env python3
"""
Eddy relay, self-hosted: a pipe between an AI assistant (MCP over Streamable HTTP) and the phone.

The MCP server lives in the phone app. The phone is not reachable from the internet,
so it keeps polling this relay over HTTPS:

  assistant ── POST /mcp (Bearer token) ──►  relay  ◄── GET  /phone/<channel>/next  (long poll) ── phone
            ◄── JSON-RPC response ────────          ── POST /phone/<channel>/reply ─────────────►

The assistant signs in like on Eddy's hosted relay (MCP authorization: dynamic registration, PKCE, refresh
tokens): its sign-in page shows a code that the user allows in Eddy, which hands over the phone's channel.
Knowing the relay's URL is not enough to reach a phone. Tokens and registrations are kept in
relay-state.json next to this file (readable only by you). The relay never builds, signs or stores apps.

Standard library only. Usage: python3 relay.py [port]   (serve it over HTTPS, e.g. with a tunnel)
"""
import base64
import hashlib
import html
import json
import os
import queue
import re
import secrets
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlencode, urlparse, urlunparse

PHONE_POLL_SECONDS = 25        # how long a phone long-poll is held open
CLAUDE_WAIT_SECONDS = 90       # how long a Claude request waits for the phone (tunnel limit ~100 s)
PHONE_OFFLINE_AFTER = 45       # no poll for this long = phone offline
SECRET_RE = re.compile(r"^[A-Za-z0-9_-]{20,64}$")
PAIR_RE = re.compile(r"^[A-HJ-NP-Z2-9]{6}$")
PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
PAIRING_TTL = 600            # a pairing code is valid for 10 minutes
CODE_TTL = 300               # OAuth authorization code
ACCESS_TTL = 3600            # access token
STATE_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay-state.json")


class State:
    """Registrations, tokens and revoked channels, saved to STATE_FILE (pairings and codes live in memory)."""

    def __init__(self):
        self.lock = threading.Lock()
        self.data = {"clients": {}, "access": {}, "refresh": {}, "revoked": []}
        self.pairings = {}   # code -> {client, host, oauth, created, state, redirect}
        self.codes = {}      # auth code -> {ch, cc, ru, cid, exp}
        if os.path.exists(STATE_FILE):
            with open(STATE_FILE) as f:
                self.data.update(json.load(f))

    def save(self):
        tmp = STATE_FILE + ".tmp"
        with open(tmp, "w") as f:
            json.dump(self.data, f)
        os.chmod(tmp, 0o600)
        os.replace(tmp, STATE_FILE)

    def issue(self, ch):
        with self.lock:
            now = time.time()
            # forget expired access tokens while we are here
            self.data["access"] = {k: v for k, v in self.data["access"].items() if v["exp"] > now}
            access, refresh = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            self.data["access"][access] = {"ch": ch, "exp": now + ACCESS_TTL}
            self.data["refresh"][refresh] = {"ch": ch}
            self.save()
        return {"access_token": access, "token_type": "Bearer", "expires_in": ACCESS_TTL,
                "refresh_token": refresh, "scope": "eddy"}

    def channel_for(self, token):
        with self.lock:
            a = self.data["access"].get(token)
            if not a or a["exp"] < time.time() or a["ch"] in self.data["revoked"]:
                return None
            return a["ch"]


state = State()


class Channel:
    """Everything the relay knows about one phone."""

    def __init__(self):
        self.to_phone = queue.Queue()
        self.waiting = {}            # relay id -> {"event", "response", "orig_id"}
        self.last_poll = 0.0
        self.lock = threading.Lock()

    def online(self):
        return time.time() - self.last_poll < PHONE_OFFLINE_AFTER


channels = {}
channels_lock = threading.Lock()


def channel(secret):
    with channels_lock:
        return channels.setdefault(secret, Channel())


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # keep stdout readable
        pass

    # ---------------------------------------------------------------- helpers
    def send_json(self, code, obj, extra_headers=None):
        body = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def send_empty(self, code):
        self.send_response(code)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def read_body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n) if n else b""

    def route(self):
        parts = [p for p in self.path.split("?")[0].split("/") if p]
        return parts

    # ---------------------------------------------------------------- GET
    def do_GET(self):
        p = self.route()
        if p == ["health"]:
            # identifies the service and the protocol version; Eddy checks it before using a relay
            return self.send_json(200, {"ok": True, "service": "eddy-relay", "protocol": 1,
                                        "auth": "oauth", "transport": ["poll"]})
        if p == [".well-known", "oauth-protected-resource"] or p == [".well-known", "oauth-protected-resource", "mcp"]:
            return self.send_json(200, {"resource": self.origin() + "/mcp", "authorization_servers": [self.origin()],
                                        "scopes_supported": ["eddy"], "bearer_methods_supported": ["header"]})
        if p in ([".well-known", "oauth-authorization-server"], [".well-known", "openid-configuration"]):
            o = self.origin()
            return self.send_json(200, {
                "issuer": o, "authorization_endpoint": o + "/authorize", "token_endpoint": o + "/token",
                "registration_endpoint": o + "/register", "response_types_supported": ["code"],
                "grant_types_supported": ["authorization_code", "refresh_token"],
                "code_challenge_methods_supported": ["S256"], "token_endpoint_auth_methods_supported": ["none"],
                "scopes_supported": ["eddy", "offline_access"]})
        if p == ["authorize"]:
            return self.authorize()
        if len(p) in (2, 3) and p[0] == "pair" and PAIR_RE.match(p[1]):
            return self.pair_get(p[1], p[2] if len(p) == 3 else "")
        if len(p) == 3 and p[0] == "phone" and p[2] == "ping" and SECRET_RE.match(p[1]):
            return self.send_json(200, {"pong": True})
        if len(p) == 3 and p[0] == "phone" and p[2] == "next" and SECRET_RE.match(p[1]):
            return self.phone_next(channel(p[1]))
        if p == ["mcp"]:
            # No server-initiated SSE stream: allowed by the Streamable HTTP spec.
            return self.send_empty(405)
        return self.send_empty(404)

    def do_DELETE(self):
        self.send_empty(405)

    # ---------------------------------------------------------------- POST
    def do_POST(self):
        p = self.route()
        if p == ["mcp"]:
            auth = self.headers.get("Authorization") or ""
            ch = state.channel_for(auth[7:]) if auth.startswith("Bearer ") else None
            if not ch:
                self.read_body()
                return self.send_json(401, {"error": "invalid_token"}, {"WWW-Authenticate":
                    f'Bearer resource_metadata="{self.origin()}/.well-known/oauth-protected-resource", scope="eddy"'})
            return self.claude_post(channel(ch), ch)
        if p == ["register"]:
            return self.register()
        if p == ["token"]:
            return self.token()
        if len(p) == 3 and p[0] == "pair" and PAIR_RE.match(p[1]) and p[2] in ("approve", "deny"):
            return self.pair_decide(p[1], p[2] == "approve")
        if len(p) == 3 and p[0] == "phone" and p[2] == "reply" and SECRET_RE.match(p[1]):
            return self.phone_reply(channel(p[1]))
        if len(p) == 3 and p[0] == "phone" and p[2] == "revoke" and SECRET_RE.match(p[1]):
            self.read_body()
            with state.lock:
                if p[1] not in state.data["revoked"]:
                    state.data["revoked"].append(p[1])
                state.data["refresh"] = {k: v for k, v in state.data["refresh"].items() if v["ch"] != p[1]}
                state.save()
            return self.send_empty(204)
        return self.send_empty(404)

    # ---------------------------------------------------------------- sign-in (OAuth + pairing code)
    def origin(self):
        proto = self.headers.get("X-Forwarded-Proto") or "https"
        return f"{proto}://{self.headers.get('Host')}"

    def register(self):
        try:
            body = json.loads(self.read_body() or b"{}")
        except ValueError:
            return self.send_json(400, {"error": "invalid_client_metadata"})
        uris = [u for u in body.get("redirect_uris") or [] if isinstance(u, str)]
        for u in uris:
            q = urlparse(u)
            loopback = q.scheme == "http" and q.hostname in ("localhost", "127.0.0.1", "::1")
            if q.scheme != "https" and not loopback:
                return self.send_json(400, {"error": "invalid_redirect_uri"})
        if not uris:
            return self.send_json(400, {"error": "invalid_redirect_uri"})
        cid = secrets.token_urlsafe(24)
        name = str(body.get("client_name") or "")[:60]
        with state.lock:
            state.data["clients"][cid] = {"r": uris, "n": name}
            state.save()
        return self.send_json(201, {"client_id": cid, "client_id_issued_at": int(time.time()), "client_name": name or None,
                                    "redirect_uris": uris, "token_endpoint_auth_method": "none",
                                    "grant_types": ["authorization_code", "refresh_token"], "response_types": ["code"]})

    @staticmethod
    def with_params(uri, params):
        u = urlparse(uri)
        q = parse_qs(u.query)
        q.update({k: [v] for k, v in params.items() if v is not None})
        return urlunparse(u._replace(query=urlencode(q, doseq=True)))

    def redirect(self, uri):
        self.send_response(302)
        self.send_header("Location", uri)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def authorize(self):
        q = {k: v[0] for k, v in parse_qs(urlparse(self.path).query).items()}
        client = state.data["clients"].get(q.get("client_id", ""))
        ru = q.get("redirect_uri", "")
        if not client or ru not in client["r"]:
            return self.page("Can't connect", "<p>This sign-in link is not valid. Start again from your assistant's connector page.</p>", 400)
        st = q.get("state")
        if q.get("response_type") != "code":
            return self.redirect(self.with_params(ru, {"error": "unsupported_response_type", "state": st}))
        if not q.get("code_challenge") or q.get("code_challenge_method") != "S256":
            return self.redirect(self.with_params(ru, {"error": "invalid_request", "error_description": "PKCE S256 required", "state": st}))
        host = urlparse(ru).hostname or ""
        with state.lock:
            now = time.time()
            state.pairings = {k: v for k, v in state.pairings.items() if now - v["created"] < PAIRING_TTL}
            code = "".join(secrets.choice(PAIR_ALPHABET) for _ in range(6))
            while code in state.pairings:
                code = "".join(secrets.choice(PAIR_ALPHABET) for _ in range(6))
            state.pairings[code] = {"client": client["n"] or host, "host": host, "created": now, "state": "pending",
                                    "oauth": {"ru": ru, "state": st, "cc": q["code_challenge"], "cid": q["client_id"]}}
        return self.pairing_page(code, client["n"] or host, host)

    def pair_get(self, code, action):
        d = state.pairings.get(code)
        if not d or time.time() - d["created"] > PAIRING_TTL:
            return self.send_json(200, {"state": "expired"})
        if action == "":
            return self.send_json(200, {"state": d["state"], "client": d["client"], "host": d["host"]})
        if action == "status":
            return self.send_json(200, {"state": d["state"], "redirect": d.get("redirect")})
        return self.send_empty(405)

    def pair_decide(self, code, approve):
        body = self.read_body()
        with state.lock:
            d = state.pairings.get(code)
            if not d or time.time() - d["created"] > PAIRING_TTL:
                return self.send_json(200, {"state": "expired"})
            if d["state"] != "pending":
                return self.send_json(409, {"state": d["state"]})
            o = d["oauth"]
            if approve:
                try:
                    ch = json.loads(body or b"{}").get("channel", "")
                except ValueError:
                    ch = ""
                if not SECRET_RE.match(ch or ""):
                    return self.send_json(400, {"error": "bad channel"})
                if ch in state.data["revoked"]:
                    state.data["revoked"].remove(ch)
                auth_code = secrets.token_urlsafe(32)
                state.codes[auth_code] = {"ch": ch, "cc": o["cc"], "ru": o["ru"], "cid": o["cid"], "exp": time.time() + CODE_TTL}
                d["state"], d["redirect"] = "approved", self.with_params(o["ru"], {"code": auth_code, "state": o["state"]})
            else:
                d["state"], d["redirect"] = "denied", self.with_params(o["ru"], {"error": "access_denied", "state": o["state"]})
        log(f"pairing {code}: {d['state']} ({d['client']})")
        return self.send_json(200, {"ok": True, "client": d["client"], "host": d["host"]})

    def token(self):
        form = {k: v[0] for k, v in parse_qs(self.read_body().decode()).items()}
        grant = form.get("grant_type")
        if grant == "authorization_code":
            with state.lock:
                c = state.codes.pop(form.get("code", ""), None)
            if not c or c["exp"] < time.time():
                return self.send_json(400, {"error": "invalid_grant"})
            if form.get("redirect_uri") and form["redirect_uri"] != c["ru"]:
                return self.send_json(400, {"error": "invalid_grant"})
            if form.get("client_id") and form["client_id"] != c["cid"]:
                return self.send_json(400, {"error": "invalid_grant"})
            digest = base64.urlsafe_b64encode(hashlib.sha256(form.get("code_verifier", "").encode()).digest()).rstrip(b"=").decode()
            if not form.get("code_verifier") or digest != c["cc"]:
                return self.send_json(400, {"error": "invalid_grant", "error_description": "PKCE verification failed"})
            return self.send_json(200, state.issue(c["ch"]))
        if grant == "refresh_token":
            r = state.data["refresh"].get(form.get("refresh_token", ""))
            if not r or r["ch"] in state.data["revoked"]:
                return self.send_json(400, {"error": "invalid_grant"})
            return self.send_json(200, state.issue(r["ch"]))
        return self.send_json(400, {"error": "unsupported_grant_type"})

    def page(self, title, body, status=200):
        doc = f"""<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>{title} · Eddy</title>
<style>:root{{--bg:#0A0A0A;--surface:#151515;--line:#2A2A2A;--fg:#EDEDED;--muted:#8A9A99;--accent:#2DE1C2}}
@media (prefers-color-scheme:light){{:root{{--bg:#F4F8F7;--surface:#FFF;--line:#D5E0DE;--fg:#0E1A1C;--muted:#5B6B6A;--accent:#0F766E}}}}
*{{box-sizing:border-box}}body{{margin:0;min-height:100vh;display:grid;place-items:center;background:var(--bg);color:var(--fg);
font:16px/1.5 system-ui,sans-serif;padding:16px}}main{{width:100%;max-width:400px;background:var(--surface);
border:1.5px solid var(--line);border-radius:18px;padding:28px 24px}}h1{{font-size:22px;margin:0 0 14px}}p{{color:var(--muted)}}
.code{{text-align:center;font:600 34px/1 ui-monospace,Menlo,monospace;letter-spacing:.12em;padding:14px;margin:8px 0 18px;
border:1.5px solid var(--line);border-radius:12px}}a.btn{{display:block;text-align:center;background:var(--accent);color:#000;
text-decoration:none;font-weight:600;padding:13px;border-radius:10px;margin-bottom:14px}}
.status{{font:13px ui-monospace,Menlo,monospace;color:var(--muted);text-align:center}}</style></head>
<body><main><h1>{title}</h1>{body}</main></body></html>""".encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(doc)))
        self.end_headers()
        self.wfile.write(doc)

    def pairing_page(self, code, client, host):
        shown = code[:3] + "-" + code[3:]
        return self.page("Connect to Eddy", f"""
<p><b style="color:var(--fg)">{html.escape(client)}</b> ({html.escape(host)}) wants to create and update apps on your phone.
Open Eddy and confirm this code:</p><div class="code">{shown}</div>
<a class="btn" href="eddy://pair?code={code}">Open Eddy</a><div class="status" id="s">Waiting for your phone…</div>
<script>const s=document.getElementById("s");async function poll(){{try{{const d=await (await fetch("/pair/{code}/status",{{cache:"no-store"}})).json();
if(d.state==="approved"){{s.textContent="Approved, going back…";location.replace(d.redirect);return;}}
if(d.state==="denied"){{s.textContent="Denied on the phone.";if(d.redirect)location.replace(d.redirect);return;}}
if(d.state==="expired"){{s.textContent="This code expired. Start again from your assistant's connector page.";return;}}}}catch(e){{}}
setTimeout(poll,2000);}}poll();</script>""")

    # ---------------------------------------------------------------- Claude side
    def claude_post(self, ch, secret):
        try:
            msg = json.loads(self.read_body() or b"null")
        except ValueError:
            return self.send_json(400, {"jsonrpc": "2.0", "id": None,
                                        "error": {"code": -32700, "message": "Parse error"}})
        if not isinstance(msg, dict):
            return self.send_json(400, {"jsonrpc": "2.0", "id": None,
                                        "error": {"code": -32600, "message": "Batch not supported"}})
        method = msg.get("method")
        is_request = "id" in msg and method is not None

        if not is_request:
            # Notification (or a response from the client): forward, nothing to wait for.
            ch.to_phone.put(msg)
            return self.send_empty(202)

        if not ch.online():
            log(f"[{secret[:6]}] {method}: phone offline")
            return self.send_json(200, {"jsonrpc": "2.0", "id": msg["id"], "error": {
                "code": -32000,
                "message": "The phone is not connected. Open Eddy on the phone and connect, then try again."}})

        # Several Claude sessions can use the same JSON-RPC ids: remap them.
        relay_id = uuid.uuid4().hex
        slot = {"event": threading.Event(), "response": None, "orig_id": msg["id"]}
        with ch.lock:
            ch.waiting[relay_id] = slot
        fwd = dict(msg)
        fwd["id"] = relay_id
        ch.to_phone.put(fwd)
        log(f"[{secret[:6]}] → phone: {method}"
            + (f" {msg.get('params', {}).get('name')}" if method == "tools/call" else ""))

        ok = slot["event"].wait(CLAUDE_WAIT_SECONDS)
        with ch.lock:
            ch.waiting.pop(relay_id, None)
        if not ok:
            log(f"[{secret[:6]}] {method}: timeout")
            return self.send_json(200, {"jsonrpc": "2.0", "id": msg["id"], "error": {
                "code": -32001, "message": "The phone did not answer in time."}})
        resp = slot["response"]
        resp["id"] = slot["orig_id"]
        headers = {}
        if method == "initialize":
            headers["Mcp-Session-Id"] = uuid.uuid4().hex
        log(f"[{secret[:6]}] ← phone: {method} ok")
        return self.send_json(200, resp, headers)

    # ---------------------------------------------------------------- phone side
    def phone_next(self, ch):
        ch.last_poll = time.time()
        try:
            msg = ch.to_phone.get(timeout=PHONE_POLL_SECONDS)
        except queue.Empty:
            ch.last_poll = time.time()
            return self.send_empty(204)
        ch.last_poll = time.time()
        return self.send_json(200, msg)

    def phone_reply(self, ch):
        ch.last_poll = time.time()
        try:
            resp = json.loads(self.read_body())
        except ValueError:
            return self.send_empty(400)
        with ch.lock:
            slot = ch.waiting.get(resp.get("id"))
        if slot:
            slot["response"] = resp
            slot["event"].set()
        return self.send_empty(204)


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8787
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    server.daemon_threads = True
    log(f"Eddy relay on http://127.0.0.1:{port}")
    server.serve_forever()


if __name__ == "__main__":
    main()
