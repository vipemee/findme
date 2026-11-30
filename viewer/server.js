/**
 * FindMe Viewer — local server (no dependencies, Node >= 14).
 *
 * Serves the static UI (public/) and a small read-only JSON API
 * over the FindMe data folder (local mirror of the Murena Workspace folder):
 *
 *   GET /api/scan            folder tree (files, sizes, dates, hist point count)
 *   GET /api/file?path=...   raw file content (relative to the root, no traversal)
 *
 * The server decrypts nothing: all decryption happens in the browser.
 * No data leaves the machine (OSM tiles are the only external requests).
 *
 * Usage:  node server.js            (default folder C:\share-murena\FindMe)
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

/** Recursively walks the root and describes each folder/file. */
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
      // hist/*.bin files are plaintext JSON containers {v, points:[base64…]}:
      // we count the points for the UI without exposing the encrypted blobs.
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
    return null; // not a readable JSON container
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
    // Anti-traversal: the resolved path must stay under the root.
    if (abs !== ROOT && !abs.startsWith(ROOT + path.sep)) {
      sendJson(res, 403, { error: 'path outside the data folder' });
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

  // Static files from public/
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
    res.writeHead(200, {
      'Content-Type': MIME[path.extname(abs)] || 'application/octet-stream',
      'Cache-Control': 'no-cache', // always serve the latest bundle.js after `npm run build`
    });
    res.end(data);
  });
});

if (require.main === module) {
  server.listen(PORT, '127.0.0.1', () => {
    console.log(`FindMe Viewer — http://127.0.0.1:${PORT}`);
    console.log(`Data folder: ${ROOT}`);
  });
}

module.exports = { scanDir, ROOT };
