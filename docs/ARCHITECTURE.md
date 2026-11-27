# Architecture FindMe — MVP (backend Murena Workspace)

Partage de position de groupe, chiffré de bout en bout, **sans serveur dédié** : le stockage et le
relais passent par **Murena Workspace (Nextcloud)** via WebDAV + liens publics, comme dans le projet
précédent ShareMyLoc. Aucun hébergement perso n'est nécessaire pour le MVP.

- Principes : voir [README.md](../README.md)
- Décisions actées (dont ADR 14 = backend Murena pour le MVP) : [DECISIONS.md](DECISIONS.md)
- Détail du stockage WebDAV et des flux : [BACKEND-WEBDAV.md](BACKEND-WEBDAV.md)
- Serveur dédié auto-hébergé (Node/TS + PostgreSQL + WebSocket + ntfy) : **option future V2**,
  le code d'amorçage est conservé dans `server/` et `docker/` (voir §9).

## 1. Vue d'ensemble

```
┌────────────────┐   HTTPS (WebDAV + OCS)   ┌─────────────────────────────┐
│  App Android   │ ◄──────────────────────► │  Murena Workspace           │
│  (Kotlin,      │   blobs chiffrés MLS     │  (Nextcloud, murena.io      │
│   org.findme.app│  + métadonnées seules   │   ou instance perso)        │
└────────────────┘                          │  dossier partagé par lien   │
                                            │  public éditable (WebDAV)   │
                                            └─────────────────────────────┘
        ▲
        │ lien d'invitation findme://join#... (QR) — membres sans compte Murena
        │ (token du lien public en identifiant WebDAV, aucun compte requis)
```

**Règle d'or : zero-knowledge.** Murena ne stocke et ne voit que des **blobs chiffrés MLS** et des
métadonnées (noms de fichiers aléatoires, tailles, dates, IP). Aucune position en clair ne transite
ni n'est stockée côté serveur.

## 2. Chiffrement de bout en bout : MLS (RFC 9420)

Chaque groupe FindMe = un **groupe MLS**, comme décidé (ADR 6).

- Le créateur du groupe crée le groupe MLS localement (mls-kmp côté Android, pur Kotlin — ADR 15).
- Les messages MLS (KeyPackage, Welcome, Commit, Proposal) sont relayés **sous forme de fichiers
  chiffrés/opaques** dans le dossier WebDAV partagé (voir BACKEND-WEBDAV.md §3) — Murena ne peut pas
  les lire.
- Une position = message MLS chiffré (epoch courante) dont le clair est un **GeoJSON RFC 7946**
  (`Point [lon, lat, alt?]`, properties `timestamp` ISO-8601 UTC, `accuracy_m`, `altitude_m`,
  `speed_mps`, `bearing_deg`, `provider`), déposé dans `pos/<membre>.bin` (position courante,
  réécrite) et `hist/YYYY-MM-DD/<membre>.bin` (historique du jour).
- Révocation : Commit MLS de retrait → nouvelle époque → l'exclu ne peut plus rien déchiffrer.
  L'admin supprime en plus les fichiers de l'exclu (DELETE WebDAV, le lien public a le droit 15).
- MLS authentifie chaque message : un membre ne peut pas forger la position d'un autre.

## 3. Authentification et rôles

Deux profils, aucun mot de passe de compte Murena saisi dans l'app :

1. **Créateur / admin** : compte Murena, connexion par **Login Flow v2** (WebView isolée, repris de
   ShareMyLoc) → **mot de passe d'application** révocable, utilisé en Basic Auth sur WebDAV pour
   créer le dossier du groupe et le **partage public éditable** via l'API OCS (`shareType=3`,
   `permissions=15` = lecture+écriture+création+suppression, mot de passe de lien optionnel).
2. **Membres** : **aucun compte requis**. Le lien d'invitation `findme://join#...` (QR code) contient
   l'URL du serveur, le token du lien public et éventuellement le mot de passe du lien. Côté WebDAV
   public (`/public.php/webdav/`), le **token sert d'identifiant** en Basic Auth.

Le mot de passe d'application est stocké chiffré côté Android (`EncryptedSharedPreferences` +
MasterKey Android Keystore, repris de ShareMyLoc). Il est révocable à tout moment dans les réglages
du compte Murena.

> Comptes locaux (email+mot de passe) : impossibles sans serveur dédié (ADR 8) → reportés au mode
> « serveur dédié » en V2. En MVP, l'authentification passe exclusivement par Murena (créateur) ou
> par lien public (membres).

## 4. Client Android (Kotlin, `org.findme.app`)

- **Localisation sans Google** : `LocationManager` (API standard), jamais `passive`, jamais le Fused
  Location de Play Services. Position « maintenant » : logique reprise de ShareMyLoc (dernière
  position réutilisée si < 2 min, sinon `requestSingleUpdate` réseau + GPS, 15 s max).
- **Partage continu** : foreground service `foregroundServiceType="location"` + notification
  persistante (obligatoire), permissions `ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`,
  `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`.
- **Batterie (ADR 10)** : intervalle **adaptatif automatique** (arrêt 5–15 min, marche 1–2 min,
  véhicule 15–30 s), filtre de distance, geofencing pour les alertes de zone, détection de mouvement
  par accéléromètre, envois batchés via alarme AlarmManager, seule la dernière position de chaque fenêtre est
  écrite. Aucun wakelock.
- **Réception sans push (ADR 11 adapté)** : pas de FCM, pas de ntfy sans serveur dédié → **polling**
  WebDAV (PROPFIND Depth:1 + GET des fichiers nouveaux via ETags) toutes les 30–60 s au premier
  plan, et en arrière-plan via alarme AlarmManager setAndAllowWhileIdle (fréquence limitée par Doze, ~15 min min) +
  geofencing local. Le « find my phone » en direct dépend donc d'un autre membre ayant l'app ouverte,
  ou de la V2.
- **Carte** : MapLibre Native + `assets/osm-style.json` (miroirs OSM, URL configurable, cache local),
  marqueurs + cercle de certitude (≤ 1 km), âge des positions affiché, positions périmées grisées.
- **Sécurité réseau** : `usesCleartextTraffic="false"` + `network_security_config` (CA système
  uniquement) — repris de ShareMyLoc.

## 5. Historique et rétention (ADR 9 adapté)

Pas de purge serveur possible (pas de serveur) → rétention **coopérative côté clients** :

- L'historique est stocké en fichiers par jour `hist/YYYY-MM-DD/<membre>.bin` (chiffré MLS).
- La rétention du groupe (défaut 30 j, choix 7/30/90/365/illimité) est stockée chiffrée dans
  `config.bin` à la création du groupe.
- À chaque synchronisation, chaque client supprime (DELETE WebDAV, droit 15) les fichiers `hist/`
  plus vieux que la rétention. Export GPX côté client à tout moment.

## 6. Web app « find my phone » (V2)

Nextcloud n'envoie pas de headers CORS sur ses endpoints WebDAV/OCS : un navigateur ne peut donc pas
appeler directement le lien public. La web app V2 nécessite donc le **mode serveur dédié** (§9, qui
ajoute CORS et un vrai push), ou un proxy CORS que l'utilisateur configure lui-même (à ses risques :
le proxy voit les métadonnées). En MVP sans serveur dédié, le repli pour retrouver un téléphone est
l'app Android d'un autre membre du groupe.

## 7. Menaces et vie privée

- **Métadonnées visibles par Murena** : existence du dossier, nombre de fichiers, tailles, dates,
  IP des clients. Contenus chiffrés. Noms de fichiers aléatoires (rien ne fuite par le nom).
- **Abus** : tout détenteur du lien peut écrire/supprimer des fichiers → le chiffrement MLS protège
  la lecture et l'authenticité ; mot de passe de lien optionnel recommandé ; révocation MLS + DELETE
  par l'admin en cas de problème.
- **RGPD** : consentement explicite à la création/rejointe d'un groupe, bouton « pause », sortie du
  groupe = suppression de ses propres fichiers + Commit MLS de départ. Hébergement UE (murena.io).
- **Transport** : HTTPS obligatoire (WebView et OkHttp : autorités système uniquement, cleartext
  bloqué côté Android).
- **Limites connues du backend Murena** : débit/quotas de l'instance (palier gratuit Murena),
  désactivation possible des liens publics éditables par l'admin de l'instance, pas de push.

## 8. Roadmap

- **MVP** : auth Murena (Login Flow v2) pour le créateur, lien public pour les membres, groupes MLS
  (invitation lien/QR), partage live Android (foreground service adaptatif), historique 30 j chiffré
  avec purge coopérative, carte MapLibre, exclusion = Commit MLS + DELETE.
- **V2** : web app « find my phone » (nécessite le serveur dédié), serveur dédié auto-hébergé
  (Node/TS + PostgreSQL + WebSocket + ntfy push — code d'amorçage dans `server/`, `docker/`),
  visibilité sélective, export GPX, passkeys, comptes locaux.
- **V3** : multi-appareils avancé, wear, hors-ligne, intégrations.

## 9. Mode « serveur dédié » (future, code d'amorçage conservé)

`server/` (Node.js + TypeScript + Fastify + Prisma, relais zero-knowledge) et `docker/`
(Docker Compose : PostgreSQL + ntfy + serveur) restent dans le dépôt pour la V2 : ils apportent le
temps réel (WebSocket), le push (UnifiedPush/ntfy), la purge serveur de la rétention, les comptes
locaux et CORS pour la web app. Le client Android devra supporter les deux backends (WebDAV Murena /
API FindMe) derrière une interface de stockage abstraite.
