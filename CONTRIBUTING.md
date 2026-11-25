# Contribuer à FindMe

Merci de votre intérêt pour FindMe ! Le projet est en phase de démarrage : toute contribution est la
bienvenue — code, documentation, tests, traductions, rapports de bug.

## Organisation du dépôt (monorepo)

- `server/` — backend Node.js + TypeScript + PostgreSQL (Fastify, Prisma)
- `android/` — client Android Kotlin (`org.findme.app`)
- `web/` — web app TypeScript (V2)
- `docker/` — déploiement auto-hébergé (Docker Compose)
- `docs/` — architecture et décisions

## Comment contribuer

1. Ouvrez une **issue** pour discuter de toute changement significatif avant d'ouvrir une PR.
2. Créez une branche dédiée : `git checkout -b feat/ma-fonctionnalite`.
3. Respectez le style du projet (Kotlin idiomatique côté Android, TypeScript strict côté serveur,
   commentaires en français acceptés, anglais bienvenu).
4. **Ne commitez jamais de secret** (clés, tokens, `.env`). Le serveur refuse le trafic non chiffré.
5. Ouvrez une **pull request** vers `main` en décrivant le changement et en référençant l'issue.

## Licence

En contribuant, vous acceptez que votre contribution soit publiée sous **AGPLv3**, comme tout le
projet (voir [LICENSE](LICENSE)).

## Lancer le projet en local

Voir le [README.md](README.md) (sections « Auto-hébergement » et « Développement »).
