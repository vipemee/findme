# Backend WebDAV — Murena Workspace (Nextcloud)

Détail du stockage et des flux pour le MVP (ADR 14). Tout transite en HTTPS ; les contenus sont
chiffrés MLS côté client (zero-knowledge). Les non-titulaires de compte Murena rejoignent par lien
public : aucun compte requis.

## 1. Endpoints

| Rôle | Endpoint | Auth |
|---|---|---|
| Créateur/admin (compte Murena) | `{server}/remote.php/dav/files/{login}/` (ou `/remote.php/webdav/`) | Basic Auth `login` + **mot de passe d'application** (Login Flow v2) |
| Membres (lien public) | `{server}/public.php/webdav/` (variante : `/public.php/dav/files/{token}/` — à vérifier sur l'instance) | Basic Auth : **token du lien** comme identifiant, mot de passe du lien si défini |
| Création du partage public | `POST {server}/ocs/v2.php/apps/files_sharing/api/v1/shares` (header `OCS-APIRequest: true`) | Basic Auth compte Murena |

- Création du lien public : `shareType=3`, `permissions=15` (lecture 1 + mise à jour 2 + création 4
  + suppression 8), `path=/FindMe/<groupId>`, `password` optionnel recommandé.
- WebDAV : `PROPFIND` (Depth:0/1), `MKCOL`, `PUT`, `GET`, `DELETE`. OkHttp côté Android
  (HttpURLConnection refuse les méthodes arbitraires). TLS = autorités système, aucune CA custom.

## 2. Arborescence du dossier de groupe

Créé par l'admin à la racine du compte Murena : `FindMe/<groupId>/`, partagé en public.

```
FindMe/<groupId>/
├── config.bin                    config chiffrée (MLS app-message) : nom du groupe, retentionDays, membres
├── keypackages/<memberId>.bin    KeyPackage MLS du membre (public par conception), pour les invitations
├── mls/<timestamp>-<rand>.bin    messages MLS opaques relayés : Welcome / Commit / Proposal (chiffrés)
├── pos/<memberId>.bin            position courante du membre (message MLS chiffré, réécrit à chaque envoi)
└── hist/YYYY-MM-DD/<memberId>.bin  historique du jour (tableau de positions MLS chiffrées, réécrit)
```

- `<groupId>` et `<memberId>` : identifiants aléatoires (128 bits, hex) — les noms de fichiers ne
  divulguent rien.
- Un fichier par membre réécrit à chaque envoi : aucun conflit d'écriture, pas de croissance infinie
  pour la position courante.

## 3. Flux

### Créer un groupe (admin, compte Murena)
1. Login Flow v2 → mot de passe d'application (stocké chiffré, Keystore).
2. `MKCOL FindMe/<groupId>/` (+ sous-dossiers).
3. Crée le groupe MLS localement, écrit `config.bin` (chiffré).
4. OCS `POST .../shares` : partage public éditable du dossier, mot de passe optionnel.
5. Génère le lien/QR d'invitation : `findme://join#server=...&token=...&group=...(&pw=...)`.
   **La clé de groupe ne passe JAMAIS par le serveur** : l'adhésion MLS se fait via KeyPackage/Welcome
   relayés dans le dossier (chiffrés), pas via une clé dans l'URL.

### Rejoindre (membre, aucun compte)
1. Scan du QR / ouverture du lien `findme://join#...`.
2. Connexion WebDAV public (token en Basic Auth).
3. Génère sa paire MLS, publie `keypackages/<memberId>.bin`.
4. L'admin (ou un membre) lit la KeyPackage, émet un Welcome MLS → `mls/...bin` ; le membre le lit
   et rejoint le groupe (epoch courante).

### Envoyer une position
1. `LocationManager` (pas de Play Services) → GeoJSON RFC 7946.
2. Chiffrement MLS (epoch courante) → blob.
3. `PUT pos/<memberId>.bin` + mise à jour de `hist/<date>/<memberId>.bin`.

### Recevoir (polling, pas de push en MVP)
1. `PROPFIND Depth:1` sur le dossier (et sous-dossiers) → liste + ETags + dates.
2. `GET` uniquement les fichiers nouveaux/modifiés.
3. Déchiffrement MLS côté client, affichage carte (MapLibre).
4. Fréquence : 30–60 s au premier plan ; alarme AlarmManager setAndAllowWhileIdle en arrière-plan (~15 min min sous
   Doze) ; geofencing local pour les alertes de zone sans polling.

### Exclure un membre (admin)
1. Commit MLS de retrait (nouvelle époque : l'exclu ne peut plus déchiffrer).
2. `DELETE` des fichiers du membre (`pos/`, `hist/`, `keypackages/`).
3. Révocation du lien public si compromis (OCS) + recréation du partage.

### Rétention (coopérative, pas de serveur)
À chaque synchro, chaque client `DELETE` les `hist/YYYY-MM-DD/` plus vieux que `retentionDays`
(lu dans `config.bin`). Export GPX côté client.

## 4. Points de vigilance (repris de ShareMyLoc)

- Liens publics éditables parfois désactivés par les admins d'instance ; vérifier sur murena.io.
- Quotas/débit de l'instance (palier gratuit Murena) : surveiller la taille du dossier.
- Un détenteur de lien peut écrire/supprimer : le chiffrement protège la lecture ; mot de passe de
  lien recommandé ; révocation par époque MLS + DELETE admin.
- CORS : Nextcloud n'autorise pas les appels WebDAV cross-origin depuis un navigateur → la web app
  V2 « find my phone » nécessite le mode serveur dédié (ou un proxy CORS configuré par l'utilisateur).
- Toujours HTTPS : `normalizeServerUrl` impose https, cleartext bloqué côté Android.
