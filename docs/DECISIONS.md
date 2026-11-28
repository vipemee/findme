# Décisions d'architecture (ADR)

Journal des décisions prises pour FindMe, dans l'ordre. Chaque entrée : décision, date, et pourquoi.

| # | Date | Décision | Pourquoi |
|---|------|----------|----------|
| 1 | 2026-02 | **Nom « FindMe »** conservé malgré les apps existantes (Find My/Find Hub, FMD sur F-Droid, un projet self-hosted « FindMe ») | Nom parlant ; pour un logiciel open source le nom n'est pas réservé. Différenciation par le code ouvert + E2E + historique. Package Android : `org.findme.app`. |
| 2 | 2026-02 | **Licence AGPLv3 partout** (serveur, web, client) | Ferme la faille « SaaS modifié » ; cohérent avec l'esprit Nextcloud / Murena Workspace. |
| 3 | 2026-02 | **Stack : Node.js/TypeScript + PostgreSQL + WebSocket/SSE** côté serveur ; web app en TypeScript ; client **Kotlin natif** | Crypto MLS-TS partageable avec le web ; large pool de contributeurs ; Kotlin natif meilleur pour la batterie qu'un framework cross-platform. |
| 4 | 2026-02 | **MVP = Android seul** (compte/groupe, partage live, historique) ; **web app « find my phone » en V2** | Livrer vite le cœur du produit ; la web app est la V2. |
| 5 | 2026-02 | **Hébergement : GitHub indépendant** (org dédié) + instance officielle auto-hébergée en Docker | Indépendance, visibilité ; l'auto-hébergement documenté reste le cœur du projet. |
| 6 | 2026-02 | **MLS complet (RFC 9420) dès le MVP**, serveur zero-knowledge (simple relais de messages chiffrés) | Standard IETF ; forward secrecy, post-compromission, révocation par époque (meilleur que « nouvelle clé + nouveau dossier »). Implémentations : MLS-TS (TS) et OpenMLS (Kotlin via UniFFI), interopérables car MLS est standardisé. |
| 7 | 2026-02 | **Compte utilisateur via Murena (Login Flow v2)** | Aucun mot de passe saisi dans l'app (WebView isolée), mot de passe d'application révocable — acquis éprouvé de ShareMyLoc. |
| 8 | 2026-02 | **Murena OAuth + comptes locaux optionnels par instance** | Les instances auto-hébergées peuvent fonctionner sans dépendre de Murena (email + Argon2id). |
| 9 | 2026-02 | **Rétention par groupe, défaut 30 jours** (choix : 7j/30j/90j/1 an/illimité), plafond configurable par instance, purge auto côté serveur, export GPX | Équilibre utilité de l'historique et minimisation des données (RGPD). |
| 10 | 2026-02 | **Batterie : intervalle adaptatif automatique** (arrêt 5–15 min, marche 1–2 min, véhicule 15–30 s), filtre de distance, geofencing, foreground service, détection de mouvement par accéléromètre, envois batchés (alarme AlarmManager) | Pas de réglage utilisateur, sobre par défaut ; meilleur que Life360 sur la conso. |
| 11 | 2026-02 | **Push : UnifiedPush (ntfy auto-hébergé)** + WebSocket en secours au premier plan | Pas de FCM ; le payload push ne contient que « synchroniser », jamais de position. |
| 12 | 2026-02 | **Cartes : tuiles OSM publiques (miroirs) + cache local + URL de tuiles configurable** ; serveur de tuiles perso en V2 | Pas de Google Maps ; MapLibre (FOSS) ; souveraineté possible via config. |
| 13 | 2026-02 | **Gouvernance de groupe simple** : admin = créateur, tous les membres se voient, exclusion = rekey MLS automatique ; visibilité sélective en V2 | Simple pour le MVP ; MLS rend la révocation propre et immédiate. |

## Mises à jour post-brainstorm

| # | Date | Décision | Pourquoi |
|---|------|----------|----------|
| 14 | 2026-02 | **Backend du MVP = Murena Workspace (Nextcloud)** : stockage/relais via WebDAV + liens publics éditables (OCS `shareType=3`, `permissions=15`). **Aucun serveur dédié pour le MVP** (0 € d'hébergement). Le serveur Node/TS (`server/`, `docker/`) est conservé comme **option V2** (temps réel WebSocket, push ntfy, purge serveur, comptes locaux, CORS pour la web app). | L'hébergement mutualisé OVH premier prix (PHP 8.5 + MySQL, pas de Node, pas de processus persistant/WebSocket/ports) ne convient pas à la stack Node ; un VPS OVH coûterait ~5 €/mois. Murena Workspace est déjà disponible, français/RGPD, et le chiffrement MLS rend le contenu illisible côté serveur. |
| 15 | 2026-11 | **Dossier privé de trace + dossier partagé réduit à la dernière position (révisé après test réel)** : tout titulaire d'un compte Murena a UN dossier privé `FindMe/solo/` (pos.bin + hist/YYYY-MM-DD.bin, chiffré par un groupe MLS mono-membre, état persisté séparément via `MlsEngines.soloEngine`) qui contient TOUTES ses positions, en mode solo comme en mode groupe. Le dossier partagé du groupe ne reçoit plus QUE la dernière position (`pos/<memberId>.bin`) — plus d'historique dans le lien public. La trace (« Ma trace ») se lit uniquement depuis le dossier privé + un **cache local systématique** (chiffré, purgé selon la rétention) : affichage rapide, résistant au réseau coupé (file d'attente hors-ligne) et aux redémarrages (nos propres blobs MLS redeviennent illisibles après restauration d'état). L'app s'ouvre d'abord sur la carte ; la création de compte Murena se fait via la WebView isolée (`/signup/` puis Login Flow v2). | Test réel (1 h en voiture) : l'historique dans le dossier partagé fuyez les non-titulaires et compliquait la trace ; un dossier privé unique rend solo et groupe identiques pour consulter SA trace, et le cache local accélère l'affichage et couvre les pannes réseau. Zéro connaissance conservé (groupe MLS mono-membre, aucune donnée en clair côté serveur). |
| 15 | 2026-02 | **Moteur MLS Android = mls-kmp** (`com.vitorpamplona.mls:mls`, pur Kotlin/KMP) plutôt qu'OpenMLS via UniFFI | OpenMLS n'est pas distribué en artifact Kotlin consommable (pas de coordonnées Maven publiées) et aucun toolchain Rust/NDK n'est disponible pour compiler ses bindings UniFFI. mls-kmp est une implémentation RFC 9420 100 % Kotlin (stdlib + crypto-kmp), testée en interop avec OpenMLS et ts-mls via les vecteurs RFC 9420 — l'interop avec la web app V2 (MLS-TS) est donc assurée par le standard, pas par la librairie. ADR 6 reste valide (MLS complet dès le MVP). |

**Conséquences de l'ADR 14 sur les ADR précédents (MVP) :**
- ADR 3 (stack serveur Node/TS) : devient la cible **V2** ; le MVP n'a pas de serveur.
- ADR 5 (GitHub + instance officielle auto-hébergée) : inchangé pour le code ; l'« instance officielle » n'existe pas en MVP (chacun utilise son compte Murena ou une instance Nextcloud perso).
- ADR 8 (comptes locaux) : **impossible sans serveur** → reporté V2. MVP : créateur = compte Murena (Login Flow v2), membres = lien public (aucun compte requis).
- ADR 9 (rétention) : pas de purge serveur → **purge coopérative côté clients** (DELETE WebDAV des `hist/` trop vieux), rétention toujours par groupe, défaut 30 j.
- ADR 11 (push UnifiedPush/ntfy) : **pas de push en MVP** → polling WebDAV 30–60 s au premier plan, alarme AlarmManager ~15 min en arrière-plan (setAndAllowWhileIdle), geofencing local. Push en V2 avec le serveur dédié.
- Web app « find my phone » (ADR 4, V2) : Nextcloud n'envoie pas de CORS sur WebDAV → la web app V2 nécessite le serveur dédié (CORS) ou un proxy perso ; repli MVP = app Android d'un autre membre.

## Reprises de ShareMyLoc (projet précédent, abandonné)

- Flux **Login Flow v2** Murena en WebView isolée (jar de cookies neuf, navigation HTTPS uniquement,
  cookies vidés en sortie) → mot de passe d'application → échangé contre un JWT FindMe.
- **Stockage chiffré** des secrets : `EncryptedSharedPreferences` + `MasterKey` AES-256-GCM (Android Keystore).
- **Carte** : MapLibre Native + `osm-style.json` (miroirs OSM `tile.openstreetmap.de`, `tileserver.memomaps.de`),
  marqueurs + cercle de certitude (polygone 48 sommets, affiché si ≤ 1 km).
- **Localisation sans Google** : `LocationManager` standard, jamais le provider `passive`,
  réutilisation de la dernière position si < 2 min, sinon `requestSingleUpdate` réseau + GPS (15 s max).
- **network_security_config** : cleartext interdit, seules les CA système approuvées.
- Format d'échange des positions : **GeoJSON RFC 7946** (Point `[lon, lat, alt?]`, properties
  `timestamp` ISO-8601 UTC, `accuracy_m`, `altitude_m`, `speed_mps`, `bearing_deg`, `provider`).

## Transformations par rapport à ShareMyLoc

- WebDAV/Nextcloud (lien public OCS) → **API REST + WebSocket de notre propre serveur** (le mode
  « backend Murena » reste documenté comme option).
- Clé de groupe symétrique AES-256-GCM → **MLS** (authentification des messages + révocation par époque).
- Java → **Kotlin natif**.
- Envoi manuel → **service foreground + envoi continu adaptatif**.
- Pas d'historique → **historique chiffré côté serveur**, rétention par groupe, purge automatique.
