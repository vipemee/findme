# FindMe Viewer

Visionneuse **locale et open source** de la trace et de la position courante FindMe,
à partir du miroir local du dossier Murena Workspace (`C:\share-murena\FindMe`).

- Serveur : Node.js pur, aucune dépendance, écoute sur `127.0.0.1` uniquement.
- Carte : [Leaflet](https://leafletjs.com) + tuiles [OpenStreetMap](https://www.openstreetmap.org) (les seules requêtes externes).
- Déchiffrement : 100 % dans le navigateur (WebCrypto : PBKDF2 + AES-256-GCM) — aucune donnée ne quitte la machine.
- Licence : AGPL-3.0-only.

## Lancer

```bash
cd viewer
npm install        # dépendances : leaflet, ts-mls (+ noble/hpke)
npm run build      # bundle navigateur (public/bundle.js)
npm start          # http://127.0.0.1:8787
```

Options : `FINDME_DATA_DIR=/chemin/vers/FindMe FINDME_PORT=8080 npm start`
(par défaut `C:\share-murena\FindMe`, port `8787`).

## Utilisation

1. Ouvrir http://127.0.0.1:8787 — l'arborescence du dossier apparaît (dossiers `solo/` et groupes, nombre de points par fichier `hist/`).
2. Cliquer sur un dossier (`solo` ou un id de groupe) pour l'afficher sur la carte.
3. Entrer la **phrase de passe** choisie dans l'app Android puis « Déverrouiller » :
   `keystore.sealed` est déchiffré dans le navigateur → la trace (polyligne) et la
   position courante (marqueur + cercle de précision) s'affichent.
   (`pos/` et `hist/` restent chiffrés MLS côté serveur — la webapp lit la trace scellée.)
4. Alternative sans clé : importer un fichier `.geojson` en clair via le panneau de gauche.

## Format de la clé scellée (`keystore.sealed`)

Produit côté app Android (Paramètres → « Exporter la clé scellée ») : la **trace en clair**
(enveloppe GeoJSON) chiffrée avec la phrase de passe de l'utilisateur — **jamais** le mot
de passe WebDAV, qui transite sur le serveur :

```
"FNDMKEY1" (8 octets) || salt (16) || iv (12) || ciphertext AES-256-GCM
clé = PBKDF2-HMAC-SHA256(phrase, salt, 600 000 itérations, 32 octets)
clair = JSON { v: 1, kind: "findme-trace", exportedAt: "…", features: [Feature, …] }
```

Voir `test/seal-format.test.js` (round-trip vérifié) et `src/decrypt.js`.

## Tests

```bash
node test/scan.test.js        # scan du dossier de données
node test/seal-format.test.js # format de la clé scellée
node test/http.test.js        # API HTTP (avec npm start en cours)
```

## Limites connues

- Sans `keystore.sealed`, seuls les métadonnées du dossier sont visibles (les blobs
  `pos/`/`hist/` restent chiffrés MLS indéchiffrables sans les clés du téléphone).
- La trace scellée est un **export daté** : relancer « Exporter la clé scellée » dans l'app
  pour publier les positions plus récentes.
