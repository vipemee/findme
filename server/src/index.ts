import Fastify from "fastify";
import fastifyJwt from "@fastify/jwt";
import fastifyWebsocket from "@fastify/websocket";
import pino from "pino";
import { loadConfig } from "./config.js";

/**
 * Point d'entrée du serveur FindMe DÉDIÉ — option V2 (ADR 14) : le MVP utilise Murena Workspace
 * (WebDAV + liens publics, voir docs/BACKEND-WEBDAV.md) et n'a aucun serveur.
 * Ce serveur apporte : WebSocket temps réel, push ntfy (UnifiedPush), purge serveur de la
 * rétention, comptes locaux, CORS pour la web app « find my phone ».
 *
 * Règle d'or : le serveur est ZERO-KNOWLEDGE pour les positions — il ne stocke et ne relaie
 * que des blobs chiffrés (MLS, RFC 9420) et des métadonnées. Voir docs/ARCHITECTURE.md §9.
 *
 * Modules à implémenter (MVP) :
 *   src/routes/auth.ts      — register/login (Argon2id), échange Murena Login Flow v2 -> JWT, refresh
 *   src/routes/devices.ts   — enregistrement des topics ntfy (UnifiedPush)
 *   src/routes/groups.ts    — CRUD groupes, invitations (token haché SHA-256), membres, keypackages
 *   src/routes/positions.ts — POST/GET de blobs chiffrés, purge selon rétention du groupe
 *   src/routes/mls.ts       — relais opaque des messages MLS (welcome/commit/proposal)
 *   src/ws.ts               — WebSocket /ws : événements position.new / mls.new / member.*
 *   src/jobs/purge.ts       — purge périodique des blobs expirés (rétention)
 *   src/push.ts             — envoi push ntfy « sync » (jamais de coordonnées dans le payload)
 */

const config = loadConfig();
const log = pino({ level: config.LOG_LEVEL });

const app = Fastify({ logger: log });

await app.register(fastifyJwt, {
  secret: config.JWT_ACCESS_SECRET,
  sign: { expiresIn: config.JWT_ACCESS_TTL },
});
await app.register(fastifyWebsocket);

// Santé (sans aucune info sensible).
app.get("/api/health", async () => ({ status: "ok", service: "findme-server" }));

// TODO(MVP): enregistrer les routes d'authentification, groupes, positions, MLS et le WS.

// Refus global du trafic non chiffré en production : derrière un reverse proxy TLS,
// répondent 426 aux requêtes HTTP claires (voir docker/ pour le déploiement).
app.addHook("onRequest", async (req, reply) => {
  if (process.env.NODE_ENV === "production" && req.protocol === "http") {
    await reply.code(426).send({ error: "HTTPS requis" });
  }
});

const start = async () => {
  try {
    await app.listen({ port: config.PORT, host: "0.0.0.0" });
    log.info({ port: config.PORT }, "serveur FindMe démarré");
  } catch (err) {
    log.error(err, "échec du démarrage");
    process.exit(1);
  }
};

start();
