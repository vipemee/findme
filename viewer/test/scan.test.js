/**
 * Test du scan du dossier de données (sans démarrer le serveur HTTP).
 *   node test/scan.test.js
 */
'use strict';
const assert = require('assert');
const { scanDir, ROOT } = require('../server.js');

const tree = scanDir(ROOT, '.');
assert.strictEqual(tree.type, 'dir');

const names = (tree.children || []).map((c) => c.name);
assert.ok(names.includes('solo'), 'dossier solo présent');

function find(node, pred) {
  if (pred(node)) return node;
  for (const c of node.children || []) { const r = find(c, pred); if (r) return r; }
  return null;
}
const soloPos = find(tree, (n) => n.type === 'file' && n.path === 'solo/pos.bin');
assert.ok(soloPos && soloPos.size > 0, 'solo/pos.bin trouvé');
const hist = find(tree, (n) => n.type === 'file' && /^solo\/hist\//.test(n.path));
assert.ok(hist && typeof hist.points === 'number' && hist.points > 0, 'points hist comptés: ' + (hist && hist.points));

console.log('scan OK — racine:', ROOT);
console.log('stores:', names.join(', '));
console.log('exemple hist:', hist.path, '=', hist.points, 'points');
