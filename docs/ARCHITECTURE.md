# Architecture FindMe

Partage de position de groupe, chiffré de bout en bout, sans service Google, serveur auto-hébergeable.

- Vision et principes : voir [README.md](../README.md)
- Décisions actées : voir [DECISIONS.md](DECISIONS.md)
- Licence : AGPLv3 (serveur, web, client)

## 1. Vue d'ensemble

```
┌────────────┐   HTTPS/WSS    ┌──────────────────────┐   SQL    ┌───────────┐
│ App Android │ ◄────────────► │ Serveur FindMe       │ ◄──────► │ PostgreSQL│
│  (Kotlin)   │  API REST + WS │  (Node/TS, Fastify)  │          │  (blobs   │
└──────┬──────┘                │  relais MLS          │          │   chiffrés│
       │ push (UnifiedPush)    │  auth: Murena ou     │          │   + méta) │
       ▼                       │  compte local        │          └───────────┘
┌────────────┐                └──────────┬───────────┘
│ ntfy       │ ◄──────────────────────────┘ (push : « synchroniser », sans données de position)
│ (auto-hébergé)                      │
└────────────┘                       ▼
                              ┌──────────────┐
                              │ Web app (V2) │  même API, MLS côté navigateur (MLS-TS)
                              │ « find my    │  pour retrouver un téléphone perdu
                              │   phone »    │
                              └──────────────┘
```

**Règle d'or : le serveur est zero-knowledge pour les positions.** Il stocke et relaie des blobs
chiffrés MLS et des messages MLS opaques (Welcome, Commit, Proposal) ; il ne détient aucune clé et ne
peut ni lire ni forger de position. Il voit en revanche les **métadonnées** (nombre de membres d'un
groupe, auteur et horodatage d'un blob, tailles, IP) — cf. §8.

## 2. Chiffrement de bout en bout : MLS (RFC 9420)

Chaque groupe FindMe = un **groupe MLS**.

- Création de groupe : le client admin crée le groupe MLS localement (OpenMLS côté Android via
  bindings Kotlin/UniFFI ; MLS-TS côté web), publie sa KeyPackage sur le serveur
  (`POST /api/groups/:id/keypackages`), puis invite les membres.
- Invitation par **lien/QR** : `findme://join#...` contenant l'URL du serveur, l'id du groupe et une
  référence d'invitation. Le serveur ne reçoit jamais de clé : les messages MLS (Welcome, etc.)
  transitent **chiffrés** via le relais (§5.4).
- Position = message MLS chiffré (epoch courante) dont le clair est un **GeoJSON RFC 7946** :
  `Point [lon, lat, alt?]`, properties `timestamp` (ISO-8601 UTC), `accuracy_m`, `altitude_m`,
  `speed_mps`, `bearing_deg`, `provider`. Le blob chiffré est ensuite stocké via l'API positions.
- Révocation : l'admin envoie un Commit MLS retirant le membre → nouvelle époque → l'exclu ne peut
  plus déchiffrer (forward secrecy + post-compromission natives). Aucun « nouveau dossier + nouvelle
  clé » comme dans l'ancien projet ShareMyLoc.
- MLS authentifie chaque message (clé de signature par membre) : un membre ne peut pas forger la
  position d'un autre, contrairement à une clé symétrique partagée.

Le serveur stocke les messages MLS relayés **sans les parser** (colonne `payload BYTEA` opaque).

## 3. Authentification

Deux fournisseurs, au choix de l'utilisateur et de l'instance :

### 3.1 Compte Murena (Login Flow v2 — acquis repris de ShareMyLoc)

1. L'app Android appelle `POST {murenaServer}/index.php/login/v2` (par défaut `https://murena.io`).
2. Ouverture de l'URL de login dans une **WebView isolée** (jar de cookies neuf — indispensable sur
   murena.io pour éviter « state token does not match » ; JS/DOM storage actifs ; cookies tiers
   refusés ; navigation non-HTTPS bloquée ; cookies/cache vidés à la sortie). L'utilisateur saisit
   ses identifiants **sur le site Murena, jamais dans l'app**.
3. Polling de l'endpoint (5 s, ~3 min max) : 404 = en attente ; 200 = réception d'un
   **mot de passe d'application** révocable.
4. L'app envoie ce mot de passe d'application au serveur FindMe : `POST /api/auth/murena`
   `{server, loginName, appPassword}`. Le serveur le **vérifie** contre l'instance Murena (PROPFIND
   WebDAV en Basic Auth, TLS autorités système) puis émet un **JWT FindMe** (accès court + refresh).
5. L'app stocke les tokens dans `EncryptedSharedPreferences` (MasterKey AES-256-GCM, Android
   Keystore — repris de ShareMyLoc).

### 3.2 Compte local (optionnel par instance)

`POST /api/auth/register` / `POST /api/auth/login` : email + mot de passe, haché **Argon2id**.
Activé/désactivé par variable d'env (`LOCAL_AUTH_ENABLED=true|false`). Passkeys (WebAuthn) en V2.

### 3.3 Sessions

JWT d'accès (15 min) + refresh (30 j, rotation, révocables côté serveur, table `RefreshToken`).
Le mot de passe d'application Murena n'est **jamais stocké** par le serveur FindMe (seul le `sub`
Murena est conservé).

## 4. Modèle de données (Prisma, voir `server/prisma/schema.prisma`)

- `User` : id, email (unique, nullable), `murenaSub` (unique, nullable), `passwordHash` (nullable,
  Argon2id), displayName, timestamps.
- `Device` : id, userId, nom de l'appareil, `pushTopic` (topic ntfy UnifiedPush), timestamps.
- `RefreshToken` : id, userId, hash, expiresAt, revokedAt.
- `Group` : id, name, createdById, `retentionDays` (défaut 30), timestamps.
- `Membership` : groupId + userId, role (`ADMIN`/`MEMBER`), joinedAt, removedAt. L'état MLS
  (index de feuille, époque) reste **côté client** ; le serveur ne stocke que l'appartenance.
- `Invite` : id, groupId, `tokenHash` (SHA-256 du token, jamais le token en clair), createdById,
  expiresAt, maxUses, usedCount.
- `PositionBlob` : id, groupId, authorId, `ciphertext` (BYTEA), `size`, createdAt, `expiresAt`
  (createdAt + rétention du groupe). **Aucune colonne de coordonnées en clair.**
- `MlsMessage` : id, groupId, fromUserId, `payload` (BYTEA opaque), `kind` (welcome/commit/proposal/
  app), createdAt, `deliveredTo` (pour le rattrapage hors-ligne).

## 5. API

Préfixe `/api`. Auth : `Authorization: Bearer <jwt>`. WS : `/ws?token=<jwt>`.

### 5.1 Auth & compte
- `POST /api/auth/register`, `POST /api/auth/login` (compte local)
- `POST /api/auth/murena` (échange mot de passe d'application → JWT)
- `POST /api/auth/refresh`, `POST /api/auth/logout`
- `GET /api/me`, `PATCH /api/me`
- `POST /api/devices` (enregistre le topic ntfy UnifiedPush de l'appareil)

### 5.2 Groupes
- `POST /api/groups` `{name, retentionDays}` → groupe (l'admin crée le groupe MLS côté client)
- `GET /api/groups` (mes groupes), `GET /api/groups/:id`
- `POST /api/groups/:id/invites` (admin) → token d'invitation (lien/QR `findme://join#...`)
- `POST /api/join` `{token}` → rejoint le groupe (crée le Membership ; le Welcome MLS est relayé ensuite)
- `DELETE /api/groups/:id/members/:userId` (admin) → exclusion (rekey MLS côté clients)
- `POST /api/groups/:id/keypackages` (publie sa KeyPackage MLS)
- `PATCH /api/groups/:id` (admin : nom, rétention)

### 5.3 Positions (blobs chiffrés)
- `POST /api/groups/:id/positions` `{ciphertext}` → stocke le blob, `expiresAt = now + retention`
- `GET /api/groups/:id/positions?since=<cursor>` → blobs pour rattrapage (déchiffrement côté client)
- `DELETE /api/groups/:id/positions` (auteur ou admin : purge de ses propres positions)

### 5.4 Relais MLS (opaque)
- `POST /api/groups/:id/mls` `{payload, kind}` → relais vers les membres (WS + file d'attente)
- `GET /api/groups/:id/mls?since=<id>` → rattrapage hors-ligne

### 5.5 WebSocket `/ws`
Événements temps réel (le contenu des positions reste chiffré ; l'événement ne contient que les
métadonnées) : `position.new {id, groupId, authorId, createdAt}`, `mls.new {id, groupId}`,
`member.joined`, `member.removed`, `group.updated`. À la réception, le client fetch les blobs puis
déchiffre (MLS).

### 5.6 Divers
- `GET /api/health`, `GET /api/config` (version, rétention max de l'instance, auth locale activée…)
- V2 : `GET /api/groups/:id/last-known` (dernier blob par membre, pour « find my phone »)

## 6. Client Android (Kotlin, `org.findme.app`)

- **Localisation sans Google** : `LocationManager` (API standard), jamais `passive`, jamais le Fused
  Location de Play Services. Position « maintenant » : reprendre la logique de ShareMyLoc (dernière
  position réutilisée si < 2 min, sinon `requestSingleUpdate` réseau + GPS, 15 s max).
- **Partage continu** : foreground service `foregroundServiceType="location"` + notification
  persistante (obligatoire), permissions `ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`,
  `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`.
- **Batterie (décision n°10)** : intervalle **adaptatif automatique** selon vitesse/activité détectée
  par accéléromètre (arrêt 5–15 min, marche 1–2 min, véhicule 15–30 s), filtre de distance, geofencing
  pour les alertes de zone, envois batchés via WorkManager (contrainte réseau), seule la dernière
  position de chaque fenêtre est envoyée. Aucun wakelock.
- **Push** : UnifiedPush (distributor au choix, ntfy par défaut). Le serveur pousse via l'API HTTP de
  l'instance ntfy auto-hébergée ; le payload ne contient **jamais** de coordonnées, juste « sync ».
  Au premier plan, WS direct.
- **Stockage des secrets** : `EncryptedSharedPreferences` + MasterKey Keystore (JWT, refresh, état MLS).
- **Carte** : MapLibre Native + `assets/osm-style.json` (tuiles OSM via miroirs, URL configurable,
  cache local). Marqueur + cercle de certitude (≤ 1 km), âge de la position affiché, positions périmées
  grisées.
- **Sécurité réseau** : `usesCleartextTraffic="false"` + `network_security_config` (CA système
  uniquement) — repris de ShareMyLoc.

## 7. Serveur (Node.js + TypeScript + PostgreSQL)

- Fastify + `@fastify/jwt` + `@fastify/websocket` + Prisma. Validation Zod de toutes les entrées.
- Rate limiting sur auth et invitations ; tokens d'invitation stockés hachés (SHA-256).
- Job de purge (cron interne) : supprime les `PositionBlob.expiresAt` et `MlsMessage` périmés selon la
  rétention du groupe (plafond `MAX_RETENTION_DAYS` au niveau instance, défaut 90 j ; le groupe peut
  descendre jusqu'à 7 j ou monter jusqu'au plafond ; défaut 30 j).
- Push sortant : POST vers ntfy (`{topic, title: "FindMe", message: "sync"}`), uniquement si le
  membre est hors-ligne (pas de WS ouverte).
- Aucun log de contenu chiffré ni de secret ; logs structurés (pino), niveau configurable.

## 8. Menaces & vie privée

- **Métadonnées visibles par le serveur** : appartenance, auteur/horodatage/taille des blobs, IP.
  Atténuation : noms de groupe et contenus chiffrés, rétention courte, pas de compte obligatoire
  (compte local), tokens d'invitation hachés. Documenté pour la transparence.
- **Abus** : un détenteur de lien d'invitation peut écrire dans le groupe → chiffrement protège la
  lecture ; MLS authentifie les auteurs ; rate limiting ; révocation par époque MLS.
- **RGPD** : consentement explicite à la création/rejointe d'un groupe, bouton « pause », suppression
  des données à la sortie (purge des blobs de l'utilisateur), hébergement UE recommandé, aucun traceur.
- **Transport** : HTTPS/WSS obligatoire (le serveur refuse le clair ; côté Android, cleartext
  bloqué par le manifeste).

## 9. Déploiement auto-hébergé (`docker/`)

`docker compose up -d --build` : PostgreSQL 16, ntfy (push), serveur FindMe (build TS → Prisma
migrate deploy → start). Reverse proxy TLS devant en production. Variables d'env : voir
`server/.env.example` et `docker/.env.example`.

## 10. Feuille de route

- **MVP** : auth (Murena + local), groupes + invitations lien/QR, relais MLS, partage live Android
  (foreground service adaptatif), historique 30 j chiffré, carte MapLibre, purge auto.
- **V2** : web app « find my phone », visibilité sélective, export GPX, tuiles auto-hébergées,
  passkeys.
- **V3** : multi-appareils avancé, wear, hors-ligne, API ouverte (ex. Home Assistant).
