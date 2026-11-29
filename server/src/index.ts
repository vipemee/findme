import Fastify from "fastify";
import fastifyJwt from "@fastify/jwt";
import fastifyWebsocket from "@fastify/websocket";
import pino from "pino";
import { loadConfig } from "./config.js";

/**
 * Entry point of the DEDICATED FindMe server — V2 option (ADR 14): the MVP uses Murena Workspace
 * (WebDAV + public links, see docs/BACKEND-WEBDAV.md) and has no server.
 * This server provides: real-time WebSocket, ntfy push (UnifiedPush), server-side retention
 * purge, local accounts, CORS for the "find my phone" web app.
 *
 * Golden rule: the server is ZERO-KNOWLEDGE for positions — it only stores and relays
 * encrypted blobs (MLS, RFC 9420) and metadata. See docs/ARCHITECTURE.md §9.
 *
 * Modules to implement (MVP):
 *   src/routes/auth.ts      — register/login (Argon2id), Murena Login Flow v2 -> JWT exchange, refresh
 *   src/routes/devices.ts   — ntfy topic registration (UnifiedPush)
 *   src/routes/groups.ts    — group CRUD, invitations (SHA-256 hashed token), members, keypackages
 *   src/routes/positions.ts — POST/GET of encrypted blobs, purge according to group retention
 *   src/routes/mls.ts       — opaque relay of MLS messages (welcome/commit/proposal)
 *   src/ws.ts               — WebSocket /ws: position.new / mls.new / member.* events
 *   src/jobs/purge.ts       — periodic purge of expired blobs (retention)
 *   src/push.ts             — ntfy "sync" push (never any coordinates in the payload)
 */

const config = loadConfig();
const log = pino({ level: config.LOG_LEVEL });

const app = Fastify({ logger: log });

await app.register(fastifyJwt, {
  secret: config.JWT_ACCESS_SECRET,
  sign: { expiresIn: config.JWT_ACCESS_TTL },
});
await app.register(fastifyWebsocket);

// Health (no sensitive info).
app.get("/api/health", async () => ({ status: "ok", service: "findme-server" }));

// TODO(MVP): register the auth, groups, positions, MLS routes and the WS.

// Global refusal of unencrypted traffic in production: behind a TLS reverse proxy,
// reply 426 to cleartext HTTP requests (see docker/ for deployment).
app.addHook("onRequest", async (req, reply) => {
  if (process.env.NODE_ENV === "production" && req.protocol === "http") {
    await reply.code(426).send({ error: "HTTPS requis" });
  }
});

const start = async () => {
  try {
    await app.listen({ port: config.PORT, host: "0.0.0.0" });
    log.info({ port: config.PORT }, "FindMe server started");
  } catch (err) {
    log.error(err, "startup failed");
    process.exit(1);
  }
};

start();
