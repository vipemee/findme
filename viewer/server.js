/**
 * FindMe Viewer — serveur local (aucune dépendance, Node >= 14).
 *
 * Sert l'interface statique (public/) et une petite API JSON en lecture seule
 * sur le dossier de données FindMe (miroir local du dossier Murena Workspace) :
 *
 *   GET /api/scan            arbre du dossier (fichiers, tailles, dates, nb de points hist)
 *   GET /api/file?path=...   contenu brut d'un fichier (relatif à la racine, sans traversal)
 *
 * Le serveur ne déchiffre rien : tout le déchiffrement se fait dans le navigateur.
 * Aucune donnée ne sort de la machine (les tuiles OSM sont les seules requêtes externes).
 *
 * Usage :  node server.js            (dossier par défaut C:\share-murena\FindMe)
 *          FINDME_DATA_DIR=/path FINDME_PORT=8080 node server.js
 */
'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const { URL } = require('url');

const ROOT = path.resolve(process.env.FINDME_DATA_DIR || 'C:\\share-murena\\FindMe');
const PORT = parseInt(process.env.FINDME_PORT || '8787', 10);
const PUBLIC = path.join(__dirname, 'public');

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon',
};

/** Parcourt récursivement la racine et décrit chaque dossier/fichier. */
function scanDir(absDir, relDir) {
  const node = { name: path.basename(absDir) || ROOT, path: relDir || '.', type: 'dir', children: [] };
  let entries;
  try {
    entries = fs.readdirSync(absDir, { withFileTypes: true });
  } catch (e) {
    node.error = String(e.message || e);
    return node;
  }
  for (const ent of entries) {
    const abs = path.join(absDir, ent.name);
    const rel = relDir === '.' ? ent.name : relDir + '/' + ent.name;
    if (ent.isDirectory()) {
      node.children.push(scanDir(abs, rel));
    } else {
      const st = fs.statSync(abs);
      const file = {
        name: ent.name,
        path: rel,
        type: 'file',
        size: st.size,
        mtime: st.mtime.toISOString(),
      };
      // Les fichiers hist/*.bin sont des conteneurs JSON {v, points:[base64…]} en clair :
      // on compte les points pour l'UI sans exposer les blobs chiffrés.
      if (/\.bin$/.test(ent.name) && /(^|\/)hist\//.test(rel)) {
        file.points = countHistPoints(abs);
      }
      node.children.push(file);
    }
  }
  node.children.sort((a, b) => (a.type === b.type ? a.name.localeCompare(b.name) : a.type === 'dir' ? -1 : 1));
  return node;
}

function countHistPoints(abs) {
  try {
    const j = JSON.parse(fs.readFileSync(abs, 'utf8'));
    return Array.isArray(j.points) ? j.points.length : null;
  } catch (e) {
    return null; // pas un conteneur JSON lisible
  }
}

function sendJson(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(body);
}

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://localhost');

  if (u.pathname === '/api/scan') {
    try {
      sendJson(res, 200, { root: ROOT, tree: scanDir(ROOT, '.') });
    } catch (e) {
      sendJson(res, 500, { error: String(e.message || e) });
    }
    return;
  }

  if (u.pathname === '/api/file') {
    const rel = u.searchParams.get('path') || '';
    const abs = path.resolve(ROOT, '.' + path.sep + rel);
    // Anti-traversal : le chemin résolu doit rester sous la racine.
    if (abs !== ROOT && !abs.startsWith(ROOT + path.sep)) {
      sendJson(res, 403, { error: 'chemin hors du dossier de données' });
      return;
    }
    fs.readFile(abs, (err, data) => {
      if (err) {
        sendJson(res, 404, { error: String(err.message || err) });
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/octet-stream', 'Cache-Control': 'no-store' });
      res.end(data);
    });
    return;
  }

  // Fichiers statiques depuis public/
  let p = decodeURIComponent(u.pathname);
  if (p === '/') p = '/index.html';
  const abs = path.join(PUBLIC, path.normalize(p).replace(/^(\.\.[/\\])+/, ''));
  if (!abs.startsWith(PUBLIC)) {
    res.writeHead(403); res.end(); return;
  }
  fs.readFile(abs, (err, data) => {
    if (err) {
      res.writeHead(404); res.end('not found'); return;
    }
    res.writeHead(200, { 'Content-Type': MIME[path.extname(abs)] || 'application/octet-stream' });
    res.end(data);
  });
});

if (require.main === module) {
  server.listen(PORT, '127.0.0.1', () => {
    console.log(`FindMe Viewer — http://127.0.0.1:${PORT}`);
    console.log(`Dossier de données : ${ROOT}`);
  });
}

module.exports = { scanDir, ROOT };
