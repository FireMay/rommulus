// Passes messages between exactly two players. It never looks into them and
// stores nothing. One Durable Object per room code; hibernation keeps waiting
// rooms free of charge.
import { DurableObject } from "cloudflare:workers";

const CODE = /^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8}$/;
const MAX_MESSAGE = 1024 * 1024;
const MAX_WAIT_MS = 6 * 60 * 60 * 1000;

export class Room extends DurableObject {
  async fetch(request) {
    const role = new URL(request.url).searchParams.get("role") === "host" ? "host" : "guest";
    const hosts = this.ctx.getWebSockets("host");
    if (role === "guest" && hosts.length === 0) return new Response("no such room", { status: 404 });
    if (role === "guest" && this.ctx.getWebSockets("guest").length > 0) return new Response("room is full", { status: 409 });
    // A host that reconnects replaces its own dead connection.
    if (role === "host") for (const old of hosts) old.close(1000, "replaced");
    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server, [role]);
    server.serializeAttachment({ role });
    if (role === "guest") this.other("guest")?.send("joined");
    await this.ctx.storage.setAlarm(Date.now() + MAX_WAIT_MS);
    return new Response(null, { status: 101, webSocket: client });
  }

  other(role) {
    return this.ctx.getWebSockets(role === "host" ? "guest" : "host").find((s) => s.readyState === WebSocket.OPEN);
  }

  webSocketMessage(socket, message) {
    if (typeof message === "string" || message.byteLength > MAX_MESSAGE) return socket.close(1009, "not allowed");
    this.other(socket.deserializeAttachment().role)?.send(message);
  }

  webSocketClose(socket) {
    this.gone(socket);
  }

  webSocketError(socket) {
    this.gone(socket);
  }

  gone(socket) {
    const { role } = socket.deserializeAttachment();
    // A replaced host must not end the game of its successor.
    if (this.ctx.getWebSockets(role).some((s) => s !== socket && s.readyState === WebSocket.OPEN)) return;
    this.other(role)?.send("left");
  }

  async alarm() {
    for (const socket of this.ctx.getWebSockets()) socket.close(1000, "room expired");
    await this.ctx.storage.deleteAll();
  }
}

export default {
  async fetch(request, env) {
    const [, kind, code] = new URL(request.url).pathname.split("/");
    if (!CODE.test(code ?? "")) return new Response("AndROMeda", { status: kind ? 404 : 200 });
    if (kind === "room") {
      if (request.headers.get("Upgrade") !== "websocket") return new Response("websocket only", { status: 426 });
      return env.ROOMS.get(env.ROOMS.idFromName(code)).fetch(request);
    }
    if (kind === "j") {
      return new Response(page(code), {
        headers: {
          "content-type": "text/html;charset=utf-8",
          "cache-control": "no-store",
          "referrer-policy": "no-referrer",
          "x-robots-tag": "noindex",
          "content-security-policy": "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'",
        },
      });
    }
    return new Response("not found", { status: 404 });
  },
};

// The invitation a messenger link opens. `code` is validated above; game name
// and address come from the fragment, are only used as text, and never reach us.
const page = (code) => `<!DOCTYPE html>
<html lang="de"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>AndROMeda – Einladung zum Mitspielen</title>
<meta property="og:title" content="Spiel mit!"><meta property="og:description" content="Einladung zu einem gemeinsamen Spiel in AndROMeda">
<style>body{margin:0;min-height:100vh;display:grid;place-items:center;background:#0b0d16;color:#eef0fb;font:17px/1.5 system-ui,sans-serif}
main{max-width:30em;padding:28px;text-align:center}h1{font-size:28px;margin:0 0 8px}p{color:#aeb5d6;margin:0 0 22px}
a{display:block;background:#6a5be6;color:#fff;text-decoration:none;font-weight:700;border-radius:14px;padding:17px}
b{display:block;font-size:34px;letter-spacing:3px;color:#fff;margin:6px 0 0}small{display:block;margin-top:26px;color:#aeb5d6}</style></head>
<body><main><h1 id="t">Spiel mit!</h1><p id="p"></p><a id="o" href="#">In AndROMeda öffnen</a>
<small id="s"></small><b>${code.slice(0, 4)}-${code.slice(4)}</b></main>
<script>
var q=new URLSearchParams(location.hash.slice(1)),g=q.get('g')||'',a=q.get('a')||'';
var de=(navigator.language||'de').toLowerCase().indexOf('de')===0,$=function(i){return document.getElementById(i)};
$('t').textContent=g||(de?'Spiel mit!':'Play along!');
$('p').textContent=de?'Du bist zum gemeinsamen Spielen eingeladen. Du brauchst die App AndROMeda und dasselbe Spiel in deiner eigenen Bibliothek.':'You are invited to play together. You need the AndROMeda app and the same game in your own library.';
$('o').textContent=de?'In AndROMeda öffnen':'Open in AndROMeda';
$('s').textContent=de?'Oder in der App „Mitspielen“ wählen und diesen Code eingeben:':'Or choose “Join a game” in the app and enter this code:';
$('o').href='andromeda://join?c=${code}'+(a?'&a='+encodeURIComponent(a):'');
</script></body></html>`;
