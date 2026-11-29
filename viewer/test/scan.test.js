/**
 * Test of the data folder scan (without starting the HTTP server).
 *   node test/scan.test.js
 */
'use strict';
const assert = require('assert');
const { scanDir, ROOT } = require('../server.js');

const tree = scanDir(ROOT, '.');
assert.strictEqual(tree.type, 'dir');

const names = (tree.children || []).map((c) => c.name);
assert.ok(names.includes('solo'), 'solo folder present');

function find(node, pred) {
  if (pred(node)) return node;
  for (const c of node.children || []) { const r = find(c, pred); if (r) return r; }
  return null;
}
const soloPos = find(tree, (n) => n.type === 'file' && n.path === 'solo/pos.bin');
assert.ok(soloPos && soloPos.size > 0, 'solo/pos.bin found');
const hist = find(tree, (n) => n.type === 'file' && /^solo\/hist\//.test(n.path));
assert.ok(hist && typeof hist.points === 'number' && hist.points > 0, 'hist points counted: ' + (hist && hist.points));

console.log('scan OK — root:', ROOT);
console.log('stores:', names.join(', '));
console.log('sample hist:', hist.path, '=', hist.points, 'points');
