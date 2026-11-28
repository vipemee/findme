/**
 * Test de bout en bout du serveur HTTP (doit tourner : npm start).
 *   node test/http.test.js
 */
'use strict';
const assert = require('assert');
const http = require('http');

function get(path) {
  return new Promise((resolve, reject) => {
    http.get({ host: '127.0.0.1', port: process.env.FINDME_PORT || 8787, path }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(chunks) }));
    }).on('error', reject);
  });
}

(async () => {
  const scan = await get('/api/scan');
  assert.strictEqual(scan.status, 200);
  const j = JSON.parse(scan.body.toString('utf8'));
  assert.ok(j.tree && j.tree.children.length >= 1, 'arbre présent');
  console.log('GET /api/scan: OK (', j.tree.children.length, 'stores )');

  const idx = await get('/');
  assert.strictEqual(idx.status, 200);
  assert.ok(idx.body.toString('utf8').includes('FindMe Viewer'));
  console.log('GET /: OK');

  const bundle = await get('/bundle.js');
  assert.strictEqual(bundle.status, 200);
  console.log('GET /bundle.js: OK (', bundle.body.length, 'octets )');

  const pos = await get('/api/file?path=solo/pos.bin');
  assert.strictEqual(pos.status, 200);
  assert.ok(pos.body.length > 0);
  console.log('GET /api/file solo/pos.bin: OK (', pos.body.length, 'octets )');

  const trav = await get('/api/file?path=' + encodeURIComponent('../../etc/passwd'));
  assert.ok(trav.status === 403 || trav.status === 404, 'traversal bloqué (' + trav.status + ')');
  console.log('anti-traversal: OK (HTTP ' + trav.status + ')');
})().catch((e) => { console.error('ÉCHEC:', e.message); process.exit(1); });
