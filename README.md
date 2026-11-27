# FindMe

Partage de position en groupe, **chiffré de bout en bout**, open source (AGPLv3), **sans aucun service Google**.

FindMe permet à un groupe de personnes (famille, amis, équipe) de partager leur position en direct et de
consulter un **historique des déplacements**, avec un chiffrement de bout en bout : le serveur ne peut
jamais lire les positions (architecture « zero-knowledge »). Une **web app** (V2) permettra de
retrouver un téléphone perdu depuis n'importe quel navigateur.

## Principes

- **Confidentialité** : chiffrement de bout en bout (MLS, RFC 9420) ; le serveur ne stocke et ne relaie
  que des blobs chiffrés. Aucune donnée n'est vendue, aucun traceur, aucun SDK d'analytics.
- **Pas de Google** : pas de Google Play Services, pas de FCM (push via UnifiedPush/ntfy), pas de
  Google Maps (MapLibre + tuiles OpenStreetMap), localisation via l'API Android standard.
- **Transparence** : code 100 % open source (AGPLv3), serveur auto-hébergeable, formats ouverts
  (GeoJSON RFC 7946, export GPX).
- **Souveraineté** : connexion possible avec un **compte Murena** (Login Flow v2, aucun mot de passe
  saisi dans l'app), ou avec un compte local sur n'importe quelle instance auto-hébergée.

> FindMe est un projet indépendant, non affilié à Murena. « Murena » est utilisé uniquement pour
> désigner le fournisseur d'identité optionnel.

## État du projet

- **MVP (en cours)** : app Android, **backend Murena Workspace** (aucun serveur à héberger, ADR 14) —
  créateur connecté par compte Murena (Login Flow v2), membres invités par lien/QR **sans compte**,
  groupes chiffrés MLS, partage de position en direct, historique 30 jours par défaut, carte
  MapLibre/OSM.
- **V2** : serveur dédié auto-hébergé (code d'amorçage dans `server/` + `docker/`) apportant
  WebSocket temps réel, push UnifiedPush/ntfy, purge serveur, comptes locaux, CORS — et donc la
  **web app « retrouver mon téléphone »**, la visibilité sélective, l'export GPX, les passkeys.
- **V3** : multi-appareils avancé, montres/wear, mode hors-ligne, intégrations.

## Architecture

Monorepo :

```
FindMe/
├── android/   Client Android en Kotlin natif (org.findme.app) — cœur du MVP
├── docs/      Architecture, backend WebDAV Murena, décisions (ADR)
├── server/    Serveur dédié Node+TS+PostgreSQL (relais zero-knowledge) — option V2
├── web/       Web app TypeScript « find my phone » — V2 (nécessite le serveur dédié, CORS)
└── docker/    Déploiement du serveur dédié (Docker Compose : PostgreSQL + ntfy + serveur) — V2
```

**MVP : aucun serveur à héberger.** Le stockage/relais est assuré par Murena Workspace (Nextcloud)
via WebDAV et liens publics éditables ; tout le contenu est chiffré de bout en bout (MLS), Murena ne
voit que des blobs chiffrés. Voir [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) et
[docs/BACKEND-WEBDAV.md](docs/BACKEND-WEBDAV.md), et [docs/DECISIONS.md](docs/DECISIONS.md) pour les
décisions prises (ADR 14 : backend Murena pour le MVP).

## 📦 Version bêta (Android) — installable dès maintenant via Obtainium

Une **version bêta** de l'app Android est disponible en téléchargement direct. Elle est
publiée sous forme de **pré-release** sur la page
[Releases](https://github.com/vipemee/findme/releases) de ce dépôt (ex. : `v0.1.0-beta1`).

⚠️ C'est une **bêta** : installez-la de préférence sur un appareil de test, et attendez la
version stable avant un usage critique.

### Installation pas à pas (méthode recommandée : Obtainium)

**Obtainium** est une petite application open source qui surveille les nouvelles versions
publiées ici et vous les propose en un appui.

1. **Installer Obtainium** sur le téléphone Android :
   - soit depuis **F-Droid** (rechercher « Obtainium »), F-Droid étant un catalogue
     d'applications open source (lui-même à installer depuis [f-droid.org](https://f-droid.org)) ;
   - soit en téléchargeant l'APK d'Obtainium sur la page
     [github.com/ImranR98/Obtainium/releases](https://github.com/ImranR98/Obtainium/releases)
     (prendre le dernier fichier `.apk`), puis en l'ouvrant depuis le gestionnaire de
     fichiers du téléphone.
2. **Autoriser l'installation** : Android demande la permission « Installer des
   applications inconnues » pour l'application utilisée (F-Droid, le navigateur ou le
   gestionnaire de fichiers). Ouvrez les **Paramètres → Applications → Accès spécial
   aux apps → Installer des apps inconnues**, puis autorisez la source concernée.
3. **Ouvrir Obtainium** → appuyer sur **« Ajouter une app »** (bouton `+`) → choisir la
   source **« GitHub »** → entrer **`vipemee/findme`** → valider.
4. Obtainium détecte automatiquement les releases du projet → sélectionner la
   **pré-release** la plus récente (ex. `v0.1.0-beta1`) qui contient un fichier
   `findme-...apk` → appuyer sur **Installer**.
5. Une fois l'installation terminée, ouvrir **FindMe** depuis le lanceur d'applications.
6. **Mises à jour** : Obtainium vérifie régulièrement les nouvelles pré-releases ;
   une notification apparaît quand une nouvelle bêta est disponible → **Mettre à jour**.

### Alternative sans Obtainium (téléchargement manuel)

1. Sur le téléphone, ouvrir dans le navigateur :
   [github.com/vipemee/findme/releases](https://github.com/vipemee/findme/releases)
2. Développer la pré-release voulue (ex. `v0.1.0-beta1`) et taper sur le fichier
   **`findme-0.1.0-beta1.apk`** pour le télécharger.
3. Ouvrir le fichier téléchargé (notification ou gestionnaire de fichiers) → autoriser
   l'installation depuis le navigateur si demandé → **Installer**.
4. Pour une bêta suivante : retélécharger le nouvel APK et l'installer par-dessus
   (la signature étant identique, la mise à jour est conservée ; sinon Android refusera
   et il faudra désinstaller l'ancienne version d'abord).

> Le processus de publication des bêtas (build, tag, pré-release, APK) est documenté dans
> [docs/RELEASE-BETA.md](docs/RELEASE-BETA.md).

## Utilisation (MVP)

1. Le créateur du groupe se connecte avec son **compte Murena** dans l'app Android (Login Flow v2 :
   aucun mot de passe saisi dans l'app) et crée le groupe → l'app crée le dossier WebDAV et le
   partage public éditable.
2. Les membres reçoivent un **lien/QR d'invitation** (`findme://join#...`) et rejoignent **sans
   compte**.
3. Chacun partage sa position en continu (chiffrée MLS) ; historique 30 j par défaut ; carte
   MapLibre/OSM.

## Développement

- Android (MVP) : ouvrir `android/` dans Android Studio (minSdk 24, targetSdk 34).
- Serveur dédié (V2) : `cd server && npm install && npx prisma migrate dev && npm run dev` ;
  déploiement : `cd docker && cp .env.example .env && docker compose up -d --build` (derrière un
  reverse proxy TLS en production — FindMe exige HTTPS).
- Web (V2) : `cd web && npm install && npm run dev`

## Licence

[AGPLv3](LICENSE) — serveur, web app et client Android. Voir aussi
[CONTRIBUTING.md](CONTRIBUTING.md) et [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
