export interface Env {
  SIGNALING_HUB: DurableObjectNamespace;
  CF_TURN_TOKEN_ID?: string;
  CF_TURN_API_TOKEN?: string;
}

interface PeerMeta {
  id: string;
  name: string;
  peerId: string | null;
}

interface ClientMessage {
  type?: string;
  target?: string;
  reason?: string;
  sdp?: string;
  candidate?: string;
  sdpMid?: string;
  sdpMLineIndex?: number;
}

interface IceServerEntry {
  urls: string | string[];
  username?: string;
  credential?: string;
}

const DEVICE_ID_RE = /^\d{9}$/;
const DEFAULT_STUN: IceServerEntry[] = [
  { urls: ["stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302"] },
];

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8" },
  });
}

async function fetchIceServers(env: Env): Promise<{ iceServers: IceServerEntry[]; turnEnabled: boolean }> {
  const tokenId = env.CF_TURN_TOKEN_ID?.trim();
  const apiToken = env.CF_TURN_API_TOKEN?.trim();
  if (!tokenId || !apiToken) {
    return { iceServers: DEFAULT_STUN, turnEnabled: false };
  }

  try {
    const res = await fetch(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(tokenId)}/credentials/generate`,
      {
        method: "POST",
        headers: {
          authorization: `Bearer ${apiToken}`,
          "content-type": "application/json",
        },
        body: JSON.stringify({ ttl: 3600 }),
      },
    );
    if (!res.ok) {
      return { iceServers: DEFAULT_STUN, turnEnabled: false };
    }
    const data = (await res.json()) as { iceServers?: IceServerEntry | IceServerEntry[] };
    const turnList = Array.isArray(data.iceServers)
      ? data.iceServers
      : data.iceServers
        ? [data.iceServers]
        : [];
    if (turnList.length === 0) {
      return { iceServers: DEFAULT_STUN, turnEnabled: false };
    }
    return { iceServers: [...DEFAULT_STUN, ...turnList], turnEnabled: true };
  } catch {
    return { iceServers: DEFAULT_STUN, turnEnabled: false };
  }
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);

    if (url.pathname === "/health") {
      return jsonResponse({ ok: true, service: "mobile-desk-signaling" });
    }

    if (url.pathname === "/api/ice-servers" && request.method === "POST") {
      let deviceId = "";
      try {
        const body = (await request.json()) as { deviceId?: string };
        deviceId = String(body.deviceId ?? "");
      } catch {
        return jsonResponse({ error: "invalid_json" }, 400);
      }
      if (!DEVICE_ID_RE.test(deviceId)) {
        return jsonResponse({ error: "invalid_device_id" }, 400);
      }
      const result = await fetchIceServers(env);
      return jsonResponse(result);
    }

    if (url.pathname === "/ws") {
      const id = url.searchParams.get("id") ?? "";
      if (!DEVICE_ID_RE.test(id)) {
        return jsonResponse({ error: "invalid_device_id" }, 400);
      }
      if (request.headers.get("upgrade")?.toLowerCase() !== "websocket") {
        return jsonResponse({ error: "expected_websocket" }, 426);
      }
      const hub = env.SIGNALING_HUB.get(env.SIGNALING_HUB.idFromName("global"));
      return hub.fetch(request);
    }

    return jsonResponse({ error: "not_found" }, 404);
  },
} satisfies ExportedHandler<Env>;

export class SignalingHub implements DurableObject {
  constructor(private readonly ctx: DurableObjectState) {}

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const id = url.searchParams.get("id") ?? "";
    const rawName = url.searchParams.get("name") ?? "Android";
    const name = rawName.slice(0, 48).trim() || "Android";

    if (!DEVICE_ID_RE.test(id)) {
      return jsonResponse({ error: "invalid_device_id" }, 400);
    }

    // Replace any stale socket registered under the same device ID.
    for (const existing of this.ctx.getWebSockets(id)) {
      this.notifyPeerDisconnected(existing);
      try {
        existing.close(1000, "replaced");
      } catch {
        // Socket may already be closed.
      }
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);

    this.ctx.acceptWebSocket(server, [id]);
    const meta: PeerMeta = { id, name, peerId: null };
    server.serializeAttachment(meta);
    this.send(server, { type: "registered", id });

    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws: WebSocket, raw: string | ArrayBuffer): Promise<void> {
    if (typeof raw !== "string") return;

    let msg: ClientMessage;
    try {
      msg = JSON.parse(raw) as ClientMessage;
    } catch {
      this.send(ws, { type: "error", message: "invalid_json" });
      return;
    }

    const sender = this.getMeta(ws);
    if (!sender) return;

    if (msg.type === "ping") {
      this.send(ws, { type: "pong" });
      return;
    }

    const targetId = typeof msg.target === "string" ? msg.target : "";
    if (!DEVICE_ID_RE.test(targetId)) {
      this.send(ws, { type: "error", message: "invalid_target" });
      return;
    }

    if (targetId === sender.id && msg.type === "call") {
      this.send(ws, { type: "call_rejected", from: targetId, reason: "busy" });
      return;
    }

    const targetWs = this.findSocket(targetId);

    switch (msg.type) {
      case "call": {
        if (!targetWs) {
          this.send(ws, { type: "call_rejected", from: targetId, reason: "offline" });
          return;
        }
        const targetMeta = this.getMeta(targetWs);
        if (targetMeta?.peerId && targetMeta.peerId !== sender.id) {
          this.send(ws, { type: "call_rejected", from: targetId, reason: "busy" });
          return;
        }
        this.setPeer(ws, targetId);
        this.setPeer(targetWs, sender.id);
        this.send(targetWs, { type: "incoming_call", from: sender.id, fromName: sender.name });
        return;
      }

      case "accept": {
        if (!targetWs) {
          this.setPeer(ws, null);
          return;
        }
        this.setPeer(ws, targetId);
        this.setPeer(targetWs, sender.id);
        this.send(targetWs, { type: "call_accepted", from: sender.id, fromName: sender.name });
        return;
      }

      case "reject": {
        this.setPeer(ws, null);
        if (targetWs) {
          const targetMeta = this.getMeta(targetWs);
          if (targetMeta?.peerId === sender.id) {
            this.setPeer(targetWs, null);
          }
          this.send(targetWs, {
            type: "call_rejected",
            from: sender.id,
            reason: msg.reason ?? "declined",
          });
        }
        return;
      }

      case "offer":
      case "answer": {
        if (!targetWs || typeof msg.sdp !== "string") return;
        this.send(targetWs, { type: msg.type, from: sender.id, sdp: msg.sdp });
        return;
      }

      case "ice": {
        if (!targetWs || typeof msg.candidate !== "string") return;
        this.send(targetWs, {
          type: "ice",
          from: sender.id,
          candidate: msg.candidate,
          sdpMid: msg.sdpMid ?? "",
          sdpMLineIndex: Number(msg.sdpMLineIndex ?? 0),
        });
        return;
      }

      case "hangup": {
        this.setPeer(ws, null);
        if (targetWs) {
          const targetMeta = this.getMeta(targetWs);
          if (targetMeta?.peerId === sender.id) {
            this.setPeer(targetWs, null);
          }
          this.send(targetWs, { type: "hangup", from: sender.id, reason: "ended" });
        }
        return;
      }

      default:
        this.send(ws, { type: "error", message: "unknown_type" });
    }
  }

  async webSocketClose(ws: WebSocket): Promise<void> {
    this.notifyPeerDisconnected(ws);
  }

  async webSocketError(ws: WebSocket): Promise<void> {
    this.notifyPeerDisconnected(ws);
  }

  private findSocket(id: string): WebSocket | null {
    const sockets = this.ctx.getWebSockets(id);
    for (const sock of sockets) {
      if (sock.readyState === WebSocket.OPEN) return sock;
    }
    return null;
  }

  private getMeta(ws: WebSocket): PeerMeta | null {
    const att = ws.deserializeAttachment();
    if (!att || typeof att !== "object") return null;
    return att as PeerMeta;
  }

  private setPeer(ws: WebSocket, peerId: string | null): void {
    const meta = this.getMeta(ws);
    if (!meta) return;
    meta.peerId = peerId;
    ws.serializeAttachment(meta);
  }

  private notifyPeerDisconnected(ws: WebSocket): void {
    const meta = this.getMeta(ws);
    if (!meta?.peerId) return;
    const peerWs = this.findSocket(meta.peerId);
    if (peerWs) {
      const peerMeta = this.getMeta(peerWs);
      if (peerMeta?.peerId === meta.id) {
        this.setPeer(peerWs, null);
      }
      this.send(peerWs, { type: "hangup", from: meta.id, reason: "disconnected" });
    }
    this.setPeer(ws, null);
  }

  private send(ws: WebSocket, payload: Record<string, unknown>): void {
    if (ws.readyState !== WebSocket.OPEN) return;
    try {
      ws.send(JSON.stringify(payload));
    } catch {
      // Ignore send failures on closing sockets.
    }
  }
}
