// Eddy relay on Cloudflare Workers.
//
//   Assistant ── POST /mcp (Bearer token) ──► relay ◄══ WebSocket /phone/<channel>/ws ══► phone
//             ◄── JSON-RPC response ────────          (hibernating: idle connections cost nothing)
//
// The assistant signs in with OAuth (MCP authorization): it registers itself (/register), opens /authorize,
// where a pairing code is shown; the user approves that code in Eddy on the phone, which hands over its
// channel; the assistant then gets a token bound to that channel. Tokens, codes and client ids are
// encrypted with TOKEN_KEY, so the relay keeps no database. The only thing stored is a "revoked" flag
// on a channel the user disconnected (Eddy → Revoke access), and how to wake the phone (a Firebase push token,
// or the user's UnifiedPush endpoint) when a request arrives while it is not connected: the push carries no content.
//
// Only signed-in requests reach a phone; /mcp/<channel> without sign-in is for self-hosted relays (relay.py).

const PHONE_POLL_MS = 25_000;        // how long a phone long poll is held open
const ASSISTANT_WAIT_MS = 90_000;    // how long an assistant request waits for the phone
const PHONE_OFFLINE_MS = 45_000;     // no poll for this long = phone offline
const PAIRING_TTL_MS = 10 * 60_000;  // a pairing code is valid for 10 minutes
const CODE_TTL_S = 300;              // OAuth authorization code
const ACCESS_TTL_S = 3600;           // access token
const SECRET_RE = /^[A-Za-z0-9_-]{20,64}$/;
const PAIR_RE = /^[A-HJ-NP-Z2-9]{6}$/;
const PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const MAX_BODY = 8 * 1024 * 1024;   // largest request body accepted (files travel inside JSON-RPC)
const MAX_IN_FLIGHT = 16;           // assistant requests waiting for one phone
const WAKE_WAIT_MS = 20_000;        // how long a request waits for a phone woken by a push
const WAKE_EVERY_MS = 10_000;       // at most one push per phone in this time

const json = (status, body, headers = {}) =>
  new Response(JSON.stringify(body), {
    status, headers: { "Content-Type": "application/json", "Cache-Control": "no-store", ...headers } });

// ------------------------------------------------------------------ sealed blobs (AES-GCM)

const b64u = (bytes) => btoa(String.fromCharCode(...new Uint8Array(bytes)))
  .replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const unb64u = (s) => Uint8Array.from(atob(s.replace(/-/g, "+").replace(/_/g, "/")), (c) => c.charCodeAt(0));

let cachedKey;
async function key(env) {
  if (!cachedKey) {
    cachedKey = await crypto.subtle.importKey("raw", unb64u(env.TOKEN_KEY), "AES-GCM", false, ["encrypt", "decrypt"]);
  }
  return cachedKey;
}

async function seal(env, obj) {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const data = new TextEncoder().encode(JSON.stringify(obj));
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv }, await key(env), data));
  const out = new Uint8Array(iv.length + ct.length);
  out.set(iv);
  out.set(ct, iv.length);
  return b64u(out);
}

async function open(env, token) {
  try {
    const raw = unb64u(token);
    const pt = await crypto.subtle.decrypt({ name: "AES-GCM", iv: raw.slice(0, 12) }, await key(env), raw.slice(12));
    return JSON.parse(new TextDecoder().decode(pt));
  } catch {
    return null;
  }
}

const now = () => Math.floor(Date.now() / 1000);

async function sha256b64u(s) {
  return b64u(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s)));
}

// ------------------------------------------------------------------ worker

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const origin = url.origin;
    const parts = url.pathname.split("/").filter(Boolean);
    const path = "/" + parts.join("/");
    const method = request.method;
    const ip = request.headers.get("CF-Connecting-IP") || "unknown";

    // ---- protections. Body size for everything. Rates: the sign-in page and pairing are opened from the
    // user's browser and phone, so they are limited per IP; the assistant's calls come from its provider's
    // shared servers, so they are limited per phone channel instead (below).
    const length = Number(request.headers.get("Content-Length") || 0);
    if (length > MAX_BODY) return json(413, { error: "Request too large" });
    if (path === "/authorize" || parts[0] === "pair") {
      if (!(await allowed(env.SIGNIN_LIMIT, "ip:" + ip))) return tooMany();
    }

    if (method === "GET" && path === "/health") {
      return json(200, { ok: true, service: "eddy-relay", protocol: 1, auth: "oauth", transport: ["websocket", "poll"] });
    }

    // ---- OAuth discovery
    if (method === "GET" && (path === "/.well-known/oauth-protected-resource"
        || path === "/.well-known/oauth-protected-resource/mcp")) {
      return json(200, { resource: origin + "/mcp", authorization_servers: [origin],
        scopes_supported: ["eddy"], bearer_methods_supported: ["header"] });
    }
    if (method === "GET" && (path === "/.well-known/oauth-authorization-server"
        || path === "/.well-known/openid-configuration")) {
      return json(200, {
        issuer: origin,
        authorization_endpoint: origin + "/authorize",
        token_endpoint: origin + "/token",
        registration_endpoint: origin + "/register",
        response_types_supported: ["code"],
        grant_types_supported: ["authorization_code", "refresh_token"],
        code_challenge_methods_supported: ["S256"],
        token_endpoint_auth_methods_supported: ["none"],
        scopes_supported: ["eddy", "offline_access"],
      });
    }
    if (method === "POST" && path === "/register") return register(request, env);
    if (method === "GET" && path === "/authorize") return authorize(url, env);
    if (method === "POST" && path === "/token") return token(request, env);

    // ---- pairing (page polls status; Eddy reads, approves or denies)
    if (parts[0] === "pair" && PAIR_RE.test(parts[1] || "") && parts.length <= 3) {
      return env.PAIRING.get(env.PAIRING.idFromName(parts[1])).fetch(request);
    }

    // ---- the MCP endpoint, signed in
    if (path === "/mcp") {
      const auth = request.headers.get("Authorization") || "";
      const claims = auth.startsWith("Bearer ") ? await open(env, auth.slice(7)) : null;
      if (!claims || claims.t !== "a" || claims.exp < now() || !SECRET_RE.test(claims.ch || "")) {
        return unauthorized(origin);
      }
      if (!(await allowed(env.TRAFFIC_LIMIT, "ch:" + claims.ch))) return tooMany();
      const forward = new Request(origin + "/mcp/" + claims.ch, request);
      return env.PHONE.get(env.PHONE.idFromName(claims.ch)).fetch(forward);
    }

    // ---- phone routes: /phone/<channel>/next|reply|revoke (the channel is the phone's credential)
    const channel = parts[1];
    const routed = parts.length === 3 && parts[0] === "phone" && ["ws", "next", "reply", "revoke", "push"].includes(parts[2]);
    if (!routed || !SECRET_RE.test(channel || "")) return new Response(null, { status: 404 });
    if (!(await allowed(env.TRAFFIC_LIMIT, "ph:" + channel))) return tooMany();
    return env.PHONE.get(env.PHONE.idFromName(channel)).fetch(request);
  },
};

async function allowed(limiter, key) {
  if (!limiter) return true;
  return (await limiter.limit({ key })).success;
}

function tooMany() {
  return json(429, { error: "Too many requests, slow down" }, { "Retry-After": "60" });
}

function unauthorized(origin) {
  return new Response(JSON.stringify({ error: "invalid_token" }), {
    status: 401,
    headers: { "Content-Type": "application/json",
      "WWW-Authenticate": `Bearer resource_metadata="${origin}/.well-known/oauth-protected-resource", scope="eddy"` },
  });
}

// ------------------------------------------------------------------ OAuth endpoints

async function register(request, env) {
  let body;
  try {
    body = await request.json();
  } catch {
    return json(400, { error: "invalid_client_metadata" });
  }
  const uris = Array.isArray(body.redirect_uris) ? body.redirect_uris.filter((u) => typeof u === "string") : [];
  if (!uris.length) return json(400, { error: "invalid_redirect_uri" });
  for (const u of uris) {
    let p;
    try { p = new URL(u); } catch { return json(400, { error: "invalid_redirect_uri" }); }
    const loopback = p.protocol === "http:" && ["localhost", "127.0.0.1", "[::1]"].includes(p.hostname);
    if (p.protocol !== "https:" && !loopback) return json(400, { error: "invalid_redirect_uri" });
  }
  const name = String(body.client_name || "").slice(0, 60);
  // the client id carries its own registration: no storage
  const clientId = await seal(env, { k: "c", r: uris, n: name });
  return json(201, {
    client_id: clientId,
    client_id_issued_at: now(),
    client_name: name || undefined,
    redirect_uris: uris,
    token_endpoint_auth_method: "none",
    grant_types: ["authorization_code", "refresh_token"],
    response_types: ["code"],
  });
}

/** Loopback redirects match on everything but the port (RFC 8252). */
function redirectAllowed(registered, uri) {
  if (registered.includes(uri)) return true;
  try {
    const u = new URL(uri);
    if (u.protocol !== "http:" || !["localhost", "127.0.0.1", "[::1]"].includes(u.hostname)) return false;
    return registered.some((r) => {
      const x = new URL(r);
      return x.protocol === u.protocol && x.hostname === u.hostname && x.pathname === u.pathname;
    });
  } catch {
    return false;
  }
}

async function authorize(url, env) {
  const q = url.searchParams;
  const client = await open(env, q.get("client_id") || "");
  const redirectUri = q.get("redirect_uri") || "";
  if (!client || client.k !== "c" || !redirectAllowed(client.r, redirectUri)) {
    return page("Can't connect", "<p>This sign-in link is not valid. Start again from your assistant's connector page.</p>", 400);
  }
  const back = (params) => {
    const r = new URL(redirectUri);
    for (const [k, v] of Object.entries(params)) if (v != null) r.searchParams.set(k, v);
    return Response.redirect(r.toString(), 302);
  };
  const state = q.get("state");
  if (q.get("response_type") !== "code") return back({ error: "unsupported_response_type", state });
  if (!q.get("code_challenge") || q.get("code_challenge_method") !== "S256") {
    return back({ error: "invalid_request", error_description: "PKCE S256 required", state });
  }
  const host = new URL(redirectUri).hostname;
  const oauth = { redirect_uri: redirectUri, state, cc: q.get("code_challenge"), cid: q.get("client_id"),
    resource: q.get("resource"), scope: q.get("scope") };
  // a fresh pairing code (retry on the rare collision)
  for (let i = 0; i < 5; i++) {
    const code = Array.from(crypto.getRandomValues(new Uint8Array(6)), (b) => PAIR_ALPHABET[b % PAIR_ALPHABET.length]).join("");
    const res = await env.PAIRING.get(env.PAIRING.idFromName(code)).fetch(new Request(url.origin + "/pair/" + code + "/init", {
      method: "POST", body: JSON.stringify({ client: client.n || host, host, oauth }) }));
    if (res.status === 201) return pairingPage(code, client.n || host, host);
  }
  return page("Busy", "<p>Try again in a moment.</p>", 503);
}

async function token(request, env) {
  let form;
  try {
    form = new URLSearchParams(await request.text());
  } catch {
    return json(400, { error: "invalid_request" });
  }
  const grant = form.get("grant_type");
  if (grant === "authorization_code") {
    const c = await open(env, form.get("code") || "");
    if (!c || c.k !== "code" || c.exp < now()) return json(400, { error: "invalid_grant" });
    if (form.get("redirect_uri") && form.get("redirect_uri") !== c.ru) return json(400, { error: "invalid_grant" });
    if (form.get("client_id") && form.get("client_id") !== c.cid) return json(400, { error: "invalid_grant" });
    const verifier = form.get("code_verifier") || "";
    if (!verifier || (await sha256b64u(verifier)) !== c.cc) {
      return json(400, { error: "invalid_grant", error_description: "PKCE verification failed" });
    }
    return issue(env, c.ch);
  }
  if (grant === "refresh_token") {
    const r = await open(env, form.get("refresh_token") || "");
    if (!r || r.k !== "r" || !SECRET_RE.test(r.ch || "")) return json(400, { error: "invalid_grant" });
    const res = await env.PHONE.get(env.PHONE.idFromName(r.ch)).fetch(new Request("https://relay/state"));
    if ((await res.json()).revoked) return json(400, { error: "invalid_grant" });
    return issue(env, r.ch);
  }
  return json(400, { error: "unsupported_grant_type" });
}

async function issue(env, ch) {
  return json(200, {
    access_token: await seal(env, { k: "a", t: "a", ch, exp: now() + ACCESS_TTL_S }),
    token_type: "Bearer",
    expires_in: ACCESS_TTL_S,
    refresh_token: await seal(env, { k: "r", ch, iat: now() }),
    scope: "eddy",
  });
}

// ------------------------------------------------------------------ pages

const MARK = `<svg viewBox="0 0 100 100" width="34" height="34" style="flex:none" fill="none" stroke-linecap="round" stroke-width="9">
<path d="M50 16 A34 34 0 1 0 84 50" stroke="#2DE1C2"/><path d="M72 50 A22 22 0 1 0 50 72" stroke="#8A9A99"/>
<path d="M50 60 A10 10 0 1 0 40 50" stroke="#2DE1C2"/></svg>`;

function page(title, body, status = 200) {
  return new Response(`<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>${title} · Eddy</title>
<style>
:root{--bg:#0A0A0A;--surface:#151515;--line:#2A2A2A;--fg:#EDEDED;--muted:#8A9A99;--accent:#2DE1C2}
@media (prefers-color-scheme:light){:root{--bg:#F4F8F7;--surface:#FFFFFF;--line:#D5E0DE;--fg:#0E1A1C;--muted:#5B6B6A;--accent:#0F766E}}
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;grid-template-columns:minmax(0,1fr);place-items:center;background:var(--bg);color:var(--fg);
font:16px/1.5 system-ui,-apple-system,sans-serif;padding:16px}
main{width:100%;max-width:400px;background:var(--surface);border:1.5px solid var(--line);border-radius:18px;padding:28px 24px}
header{display:flex;align-items:center;gap:12px;margin-bottom:14px}
h1{font-size:22px;font-weight:600;margin:0;white-space:nowrap}p{color:var(--muted);margin:0 0 16px}
.code{display:flex;align-items:center;justify-content:center;gap:10px;padding:14px 12px;margin:8px 0 18px;
border:1.5px solid var(--line);border-radius:12px;color:var(--fg)}
.code span{font:600 34px/1 ui-monospace,Menlo,monospace;letter-spacing:.12em}
.code button{flex:none;background:none;border:0;padding:8px;border-radius:8px;color:var(--muted);cursor:pointer;line-height:0}
.code button:hover{background:var(--line)}
a.btn{display:block;text-align:center;background:var(--accent);color:#000;text-decoration:none;font-weight:600;
padding:13px;border-radius:10px;margin-bottom:14px}
.status{font:13px ui-monospace,Menlo,monospace;color:var(--muted);text-align:center}
</style></head><body><main><header>${MARK}<h1>${title}</h1></header>${body}</main></body></html>`,
    { status, headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" } });
}

function pairingPage(code, client, host) {
  const shown = code.slice(0, 3) + "-" + code.slice(3);
  const esc = (s) => String(s).replace(/[&<>"]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
  return page("Connect to Eddy", `
<p><b style="color:var(--fg)">${esc(client)}</b> (${esc(host)}) wants to create and update apps on your phone.
Open Eddy and confirm this code:</p>
<div class="code"><span>${shown}</span><button id="copy" aria-label="Copy code" title="Copy code">
<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
<rect x="8" y="8" width="12" height="12" rx="2.5"/><path d="M4 15V6.5A2.5 2.5 0 0 1 6.5 4H15"/></svg></button></div>
<a class="btn" href="eddy://pair?code=${code}">Open Eddy</a>
<div class="status" id="s">Waiting for your phone…</div>
<script>
const s = document.getElementById("s");
document.getElementById("copy").onclick = async () => {
  try { await navigator.clipboard.writeText("${code}"); s.textContent = "Code copied"; setTimeout(() => s.textContent = "Waiting for your phone…", 1500); } catch (e) {}
};
async function poll() {
  try {
    const r = await fetch("/pair/${code}/status", { cache: "no-store" });
    const d = await r.json();
    if (d.state === "approved") { s.textContent = "Approved, going back…"; location.replace(d.redirect); return; }
    if (d.state === "denied") { s.textContent = "Denied on the phone."; if (d.redirect) location.replace(d.redirect); return; }
    if (d.state === "expired") { s.textContent = "This code expired. Start again from your assistant's connector page."; return; }
  } catch (e) {}
  setTimeout(poll, 2000);
}
poll();
</script>`);
}

// ------------------------------------------------------------------ Durable Objects

/** One pairing request, named by its code; lives in memory for PAIRING_TTL_MS. */
export class Pairing {
  constructor(state, env) {
    this.env = env;
    this.data = null;
  }

  expired() {
    return !this.data || Date.now() - this.data.created > PAIRING_TTL_MS;
  }

  async fetch(request) {
    const parts = new URL(request.url).pathname.split("/").filter(Boolean);
    const action = parts[2] || "";
    if (action === "init" && request.method === "POST") {
      if (!this.expired()) return new Response(null, { status: 409 });
      this.data = { ...(await request.json()), created: Date.now(), state: "pending" };
      return new Response(null, { status: 201 });
    }
    if (this.expired()) return json(200, { state: "expired" });
    const d = this.data;
    if (action === "" && request.method === "GET") {
      return json(200, { state: d.state, client: d.client, host: d.host });
    }
    if (action === "status" && request.method === "GET") {
      return json(200, { state: d.state, redirect: d.redirect });
    }
    if (action === "approve" && request.method === "POST") {
      if (d.state !== "pending") return json(409, { state: d.state });
      let body;
      try { body = await request.json(); } catch { return json(400, { error: "bad request" }); }
      if (!SECRET_RE.test(body.channel || "")) return json(400, { error: "bad channel" });
      const code = await seal(this.env, { k: "code", ch: body.channel, cc: d.oauth.cc, ru: d.oauth.redirect_uri,
        cid: d.oauth.cid, exp: now() + CODE_TTL_S });
      const r = new URL(d.oauth.redirect_uri);
      r.searchParams.set("code", code);
      if (d.oauth.state != null) r.searchParams.set("state", d.oauth.state);
      d.state = "approved";
      d.redirect = r.toString();
      return json(200, { ok: true, client: d.client, host: d.host });
    }
    if (action === "deny" && request.method === "POST") {
      if (d.state !== "pending") return json(409, { state: d.state });
      const r = new URL(d.oauth.redirect_uri);
      r.searchParams.set("error", "access_denied");
      if (d.oauth.state != null) r.searchParams.set("state", d.oauth.state);
      d.state = "denied";
      d.redirect = r.toString();
      return json(200, { ok: true });
    }
    return new Response(null, { status: 405 });
  }
}

/**
 * One phone, named by its channel. The phone holds a WebSocket (/phone/<channel>/ws) that the object accepts
 * with the Hibernation API: while nothing happens the object is evicted from memory and costs nothing; it wakes
 * on a message. The runtime answers the phone's "ping" keepalives without waking it. The long poll
 * (/next + /reply) is kept for older clients. Only "revoked" is stored.
 */
export class Phone {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.wakers = [];         // resolvers of requests waiting for a woken phone to connect
    this.lastWake = 0;
    this.storage = state.storage;
    this.toPhone = [];        // long poll: messages waiting for the next poll
    this.pollers = [];        // long poll: resolvers of polls waiting for a message
    this.waiting = new Map(); // relay id -> { resolve } (lives only while an assistant request is open)
    this.lastPoll = 0;
    this.revoked = undefined;
    state.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  async isRevoked() {
    if (this.revoked === undefined) this.revoked = (await this.storage.get("revoked")) === true;
    return this.revoked;
  }

  sockets() {
    return this.state.getWebSockets();
  }

  online() {
    return this.sockets().length > 0 || this.pollers.length > 0 || Date.now() - this.lastPoll < PHONE_OFFLINE_MS;
  }

  push(msg) {
    const ws = this.sockets()[0];
    if (ws) {
      ws.send(JSON.stringify(msg));
      return;
    }
    const poller = this.pollers.shift();
    if (poller) poller(msg);
    else this.toPhone.push(msg);
  }

  async fetch(request) {
    const url = new URL(request.url);
    const parts = url.pathname.split("/").filter(Boolean);
    if (parts[0] === "state") return json(200, { revoked: await this.isRevoked() });
    if (await this.isRevoked()) {
      // a disconnected channel: the assistant must sign in again, the old phone must not be reached
      if (parts[0] === "mcp") return unauthorized(url.origin);
      return new Response(null, { status: 410 });
    }
    if (parts[0] === "mcp") {
      if (request.method === "POST") return this.assistant(request);
      return new Response(null, { status: 405 }); // no server-initiated SSE stream (allowed by the spec)
    }
    if (parts[2] === "ws") {
      if (request.headers.get("Upgrade") !== "websocket") return new Response("Expected a WebSocket", { status: 426 });
      for (const old of this.sockets()) old.close(1000, "replaced"); // one connection per phone
      const [client, server] = Object.values(new WebSocketPair());
      this.state.acceptWebSocket(server);
      return new Response(null, { status: 101, webSocket: client });
    }
    if (parts[2] === "push" && request.method === "POST") {
      // How to wake the phone: {token} (Firebase), {endpoint} (UnifiedPush), or {} to stop (Disconnect in Eddy).
      // {endpoint, test} only sends the test text to the endpoint, so Eddy can check it before saving.
      let body;
      try { body = await request.json(); } catch { return new Response(null, { status: 400 }); }
      const t = typeof body.token === "string" ? body.token : "";
      const e = typeof body.endpoint === "string" ? body.endpoint : "";
      if (t.length > 4096 || (e && !validEndpoint(e, url))) return new Response(null, { status: 400 });
      if (e && typeof body.test === "string") {
        const r = await sendUnifiedPush(e, body.test.slice(0, 64));
        return r === "ok" ? new Response(null, { status: 204 }) : json(502, { error: r });
      }
      await this.storage.delete(["fcm", "up"]);
      if (t) await this.storage.put("fcm", t);
      if (e) await this.storage.put("up", e);
      return new Response(null, { status: 204 });
    }
    if (parts[2] === "next" && request.method === "GET") return this.next();
    if (parts[2] === "reply" && request.method === "POST") return this.reply(request);
    if (parts[2] === "revoke" && request.method === "POST") {
      await this.storage.put("revoked", true);
      this.revoked = true;
      await this.storage.delete(["fcm", "up"]);
      for (const p of this.pollers.splice(0)) p(null);
      for (const ws of this.sockets()) ws.close(4001, "revoked");
      return new Response(null, { status: 204 });
    }
    return new Response(null, { status: 405 });
  }

  // ---- WebSocket (hibernation handlers)

  async webSocketMessage(ws, data) {
    if (typeof data !== "string") return;
    if (data === "ready") { // a phone that just connected: hand it the requests that woke it
      for (const w of this.wakers.splice(0)) w(true);
      return;
    }
    let resp;
    try {
      resp = JSON.parse(data);
    } catch {
      return;
    }
    const slot = this.waiting.get(resp && resp.id);
    if (slot) slot.resolve(resp);
  }

  async webSocketClose(ws, code) {
    try { ws.close(code === 1005 ? 1000 : code, "bye"); } catch {}
  }

  async webSocketError() {}

  // ---- assistant side

  async assistant(request) {
    let msg;
    try {
      msg = await request.json();
    } catch {
      return json(400, { jsonrpc: "2.0", id: null, error: { code: -32700, message: "Parse error" } });
    }
    if (!msg || typeof msg !== "object" || Array.isArray(msg)) {
      return json(400, { jsonrpc: "2.0", id: null, error: { code: -32600, message: "Batch not supported" } });
    }
    const isRequest = "id" in msg && typeof msg.method === "string";
    if (!isRequest) {
      if (this.online()) this.push(msg); // notification or client response: nothing to wait for
      return new Response(null, { status: 202 });
    }
    // Assistant apps ask every connector what it offers whenever they open (initialize, tools/list, ...):
    // answered from the phone's last answer, so they do not wake it. Only real work (tools/call) does.
    const cacheKey = cacheKeyFor(msg);
    if (cacheKey && !this.online()) {
      const cached = await this.storage.get(cacheKey);
      if (cached) {
        const headers = msg.method === "initialize" ? { "Mcp-Session-Id": crypto.randomUUID() } : {};
        return json(200, { ...cached, jsonrpc: "2.0", id: msg.id }, headers);
      }
    }
    if (!this.online() && !(await this.wake())) {
      return json(200, { jsonrpc: "2.0", id: msg.id, error: { code: -32000,
        message: "The phone is not connected. Open Eddy on the phone and connect, then try again." } });
    }
    if (this.waiting.size >= MAX_IN_FLIGHT) {
      return json(200, { jsonrpc: "2.0", id: msg.id, error: { code: -32002,
        message: "Too many requests in flight for this phone. Wait for the previous ones." } });
    }
    // several assistant sessions can use the same JSON-RPC ids: remap them
    const relayId = crypto.randomUUID();
    const response = new Promise((resolve) => {
      this.waiting.set(relayId, { resolve });
      setTimeout(() => resolve(null), ASSISTANT_WAIT_MS);
    });
    this.push({ ...msg, id: relayId });
    const resp = await response;
    this.waiting.delete(relayId);
    if (!resp) {
      return json(200, { jsonrpc: "2.0", id: msg.id, error: { code: -32001,
        message: "The phone did not answer in time." } });
    }
    resp.id = msg.id;
    if (cacheKey) {
      const { id, ...keep } = resp;
      await this.storage.put(cacheKey, keep);
    }
    const headers = msg.method === "initialize" ? { "Mcp-Session-Id": crypto.randomUUID() } : {};
    return json(200, resp, headers);
  }

  /** Wakes the phone with a push and waits for its WebSocket. False if it has no push token or did not come. */
  async wake() {
    const up = await this.storage.get("up");
    const token = up ? null : await this.storage.get("fcm");
    if (!up && (!token || !this.env.FCM_SERVICE_ACCOUNT)) return false;
    const came = new Promise((resolve) => {
      this.wakers.push(resolve);
      setTimeout(() => resolve(false), WAKE_WAIT_MS);
    });
    if (Date.now() - this.lastWake > WAKE_EVERY_MS) {
      this.lastWake = Date.now();
      const r = up ? await sendUnifiedPush(up, "wake") : await sendPush(this.env, token);
      if (r === "unregistered") await this.storage.delete(up ? "up" : "fcm");
      if (r !== "ok") {
        for (const w of this.wakers.splice(0)) w(false);
        return false;
      }
    }
    return (await came) && this.online();
  }

  // ---- long poll (older clients)

  async next() {
    this.lastPoll = Date.now();
    const queued = this.toPhone.shift();
    if (queued) return json(200, queued);
    const msg = await new Promise((resolve) => {
      this.pollers.push(resolve);
      setTimeout(() => {
        const i = this.pollers.indexOf(resolve);
        if (i >= 0) this.pollers.splice(i, 1);
        resolve(null);
      }, PHONE_POLL_MS);
    });
    this.lastPoll = Date.now();
    return msg ? json(200, msg) : new Response(null, { status: 204 });
  }

  async reply(request) {
    this.lastPoll = Date.now();
    let resp;
    try {
      resp = await request.json();
    } catch {
      return new Response(null, { status: 400 });
    }
    const slot = this.waiting.get(resp && resp.id);
    if (slot) slot.resolve(resp);
    return new Response(null, { status: 204 });
  }
}

// ------------------------------------------------------------------ push (Firebase Cloud Messaging, HTTP v1)

let fcmAuth = null; // { token, exp }

async function fcmAccessToken(sa) {
  if (fcmAuth && fcmAuth.exp > now() + 60) return fcmAuth.token;
  const iat = now();
  const enc = (o) => b64u(new TextEncoder().encode(JSON.stringify(o)));
  const unsigned = enc({ alg: "RS256", typ: "JWT" }) + "." + enc({
    iss: sa.client_email, scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token", iat, exp: iat + 3600 });
  const der = Uint8Array.from(atob(sa.private_key.replace(/-----[^-]+-----/g, "").replace(/\s/g, "")), (c) => c.charCodeAt(0));
  const k = await crypto.subtle.importKey("pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", k, new TextEncoder().encode(unsigned));
  const res = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=" + unsigned + "." + b64u(sig) });
  if (!res.ok) throw new Error("FCM auth " + res.status);
  const j = await res.json();
  fcmAuth = { token: j.access_token, exp: iat + (j.expires_in || 3600) };
  return fcmAuth.token;
}

/** A high-priority data push with no content: "ok", "unregistered" (forget the token) or "error". */
/** Storage key for the answer to a discovery request the relay may give for a sleeping phone, or null. */
function cacheKeyFor(msg) {
  const p = msg.params || {};
  if (p.cursor) return null;
  switch (msg.method) {
    case "initialize": return "c:initialize:" + (p.protocolVersion || "");
    case "tools/list": case "resources/list": case "resources/templates/list": case "prompts/list":
    case "server/discover": case "ping":
      return "c:" + msg.method;
    default: return null;
  }
}

async function sendPush(env, token) {
  try {
    const sa = JSON.parse(env.FCM_SERVICE_ACCOUNT);
    const res = await fetch(`https://fcm.googleapis.com/v1/projects/${sa.project_id}/messages:send`, {
      method: "POST",
      headers: { "Authorization": "Bearer " + await fcmAccessToken(sa), "Content-Type": "application/json" },
      body: JSON.stringify({ message: { token, data: { wake: "1" }, android: { priority: "HIGH", ttl: "20s" } } }) });
    if (res.ok) return "ok";
    const text = await res.text();
    console.log("FCM " + res.status + " " + text.slice(0, 300));
    return res.status === 404 || text.includes("UNREGISTERED") ? "unregistered" : "error";
  } catch (e) {
    console.log("FCM " + e);
    return "error";
  }
}

// ------------------------------------------------------------------ push (UnifiedPush: the user's own server)

/** An https URL on another host (never this relay), of a sane length. */
function validEndpoint(e, self) {
  try {
    const u = new URL(e);
    return e.length <= 2048 && u.protocol === "https:" && u.host !== self.host;
  } catch {
    return false;
  }
}

/** Posts a short text to a UnifiedPush endpoint: "ok", "unregistered" or the problem. */
async function sendUnifiedPush(endpoint, text) {
  try {
    const res = await fetch(endpoint, { method: "POST", body: text,
      headers: { "Content-Type": "application/octet-stream", "TTL": "30", "Urgency": "high" } });
    if (res.ok) return "ok";
    console.log("UnifiedPush " + res.status);
    return res.status === 404 || res.status === 410 ? "unregistered" : "HTTP " + res.status;
  } catch (e) {
    console.log("UnifiedPush " + e);
    return "unreachable";
  }
}
