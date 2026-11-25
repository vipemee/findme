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

- **MVP (en cours)** : app Android — compte (Murena ou local), création de groupe, invitation par
  lien/QR, partage de position en direct, historique 30 jours par défaut, carte MapLibre/OSM.
- **V2** : web app « retrouver mon téléphone », visibilité sélective dans le groupe, export GPX,
  serveur de tuiles auto-hébergé, passkeys (WebAuthn).
- **V3** : multi-appareils avancé, montres/wear, mode hors-ligne, intégrations (API ouverte).

## Architecture

Monorepo :

```
FindMe/
├── server/    Backend Node.js + TypeScript + PostgreSQL (API REST + WebSocket, relais MLS zero-knowledge)
├── android/   Client Android en Kotlin natif (org.findme.app)
├── web/       Web app TypeScript (V2)
├── docker/    Déploiement auto-hébergé (Docker Compose : PostgreSQL + ntfy + serveur)
└── docs/      Architecture et décisions (ADR)
```

Voir [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) pour le détail (flux chiffrés MLS, modèle de données,
API, stratégie batterie Android) et [docs/DECISIONS.md](docs/DECISIONS.md) pour les décisions prises.

## Auto-hébergement (quickstart)

```bash
cd docker
cp .env.example .env   # éditer les secrets
 docker compose up -d --build
```

Le serveur écoute sur le port 3000 (HTTP). En production, placez-le derrière un reverse proxy TLS
(Caddy, Traefik, nginx) — FindMe **exige HTTPS**.

## Développement

- Serveur : `cd server && npm install && npx prisma migrate dev && npm run dev`
- Android : ouvrir `android/` dans Android Studio (minSdk 24, targetSdk 34).
- Web (V2) : `cd web && npm install && npm run dev`

## Licence

[AGPLv3](LICENSE) — serveur, web app et client Android. Voir aussi
[CONTRIBUTING.md](CONTRIBUTING.md) et [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
