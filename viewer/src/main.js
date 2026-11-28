/**
 * FindMe Viewer — logique d'interface.
 * Scanne l'API du serveur local, déchiffre (si déverrouillé) les blobs MLS
 * de pos/ et hist/, et affiche la trace + la position courante sur une carte OSM.
 */
import { unsealKeystore, traceFeatures } from './decrypt.js';

const $ = (id) => document.getElementById(id);
const map = L.map('map').setView([48.8566, 2.3522], 5);
L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
  maxZoom: 19,
  attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>',
}).addTo(map);

let traceLayer = null;   // polyline + marqueurs
let sealedTrace = null;  // features GeoJSON déchiffrées depuis keystore.sealed
let passphrase = null;   // phrase saisie (gardée en mémoire uniquement)
let sealedMtime = null;  // mtime du keystore.sealed déjà déchiffré
let scanData = null;
let activeStore = null;  // chemin du dossier sélectionné (solo/… ou <groupId>/…)

/* ---------- scan ---------- */

async function refreshScan() {
  const r = await fetch('/api/scan');
  scanData = await r.json();
  $('rootPath').textContent = scanData.root;
  renderTree(scanData.tree);
  // Re-déchiffre automatiquement la trace scellée si keystore.sealed a changé
  // (l'app Android la re-scelle à chaque position publiée).
  if (passphrase) {
    const sealed = findFile(scanData.tree, 'keystore.sealed');
    if (sealed && sealed.mtime !== sealedMtime) {
      try {
        sealedTrace = traceFeatures(await unsealKeystore(await fetchFile(sealed.path), passphrase));
        sealedMtime = sealed.mtime;
        drawFeatures(sealedTrace);
        setStatus(`Déverrouillé ✔ — ${sealedTrace.length} point(s) (trace mise à jour ${fmtTs(sealedMtime)})`, 'ok');
      } catch (e) { setStatus('Échec du déverrouillage : ' + e.message, 'err'); }
    }
  }
  if (activeStore) await showStore(activeStore);
}

function renderTree(node) {
  const el = $('tree');
  el.innerHTML = '';
  el.appendChild(treeNode(node, 0));
}

function treeNode(node, depth) {
  const ul = document.createElement('ul');
  const li = document.createElement('li');
  const label = document.createElement('span');
  label.className = 'label';
  if (node.type === 'dir') {
    label.textContent = '📁 ' + node.name;
    li.className = 'dir';
    // Un "store" = dossier contenant pos.bin ou un sous-dossier pos/ + hist/
    if (depth === 1) {
      label.title = 'Cliquer pour afficher ce dossier sur la carte';
      label.onclick = () => selectStore(node.path);
    }
  } else {
    li.className = 'file';
    label.textContent = '📄 ' + node.name;
    const meta = document.createElement('span');
    meta.className = 'meta';
    meta.textContent = ` ${(node.size / 1024).toFixed(1)} Ko · ${fmtTs(node.mtime)}`;
    label.appendChild(meta);
    if (node.name === 'keystore.sealed') label.insertAdjacentHTML('beforeend', '<span class="badge sealed">scellée</span>');
    else if (/\.bin$/.test(node.name)) label.insertAdjacentHTML('beforeend', '<span class="badge enc">MLS</span>');
    if (typeof node.points === 'number') label.insertAdjacentHTML('beforeend', `<span class="badge">${node.points} pts</span>`);
  }
  li.appendChild(label);
  if (node.children && node.children.length) {
    for (const c of node.children) li.appendChild(treeNode(c, depth + 1));
  }
  ul.appendChild(li);
  return ul;
}

function selectStore(p) {
  activeStore = p;
  document.querySelectorAll('.tree .label.active').forEach((e) => e.classList.remove('active'));
  showStore(p);
}

/* ---------- collecte + déchiffrement ---------- */

async function fetchFile(p) {
  const r = await fetch('/api/file?path=' + encodeURIComponent(p));
  if (!r.ok) throw new Error(p + ' → HTTP ' + r.status);
  return new Uint8Array(await r.arrayBuffer());
}

async function fetchJsonFile(p) {
  const r = await fetch('/api/file?path=' + encodeURIComponent(p));
  if (!r.ok) throw new Error(p + ' → HTTP ' + r.status);
  return r.json();
}

async function showStore(storePath) {
  if (!scanData) return;
  const storeNode = findNode(scanData.tree, storePath);
  if (!storeNode) return;
  if (!sealedTrace) {
    setStatus('Dossier ' + storePath + ' : blobs chiffrés MLS — déverrouillez avec votre phrase de passe pour lire la trace.', 'err');
    return;
  }
  drawFeatures(sealedTrace);
  setStatus(`${sealedTrace.length} point(s) de la trace scellée — dossier ${storePath}`, 'ok');
}

function findNode(node, p) {
  if (node.path === p) return node;
  for (const c of node.children || []) {
    const r = findNode(c, p);
    if (r) return r;
  }
  return null;
}

/* ---------- carte ---------- */

function clearTrace() {
  if (traceLayer) { map.removeLayer(traceLayer); traceLayer = null; }
}

/** Formate un timestamp ISO-8601 UTC en heure locale du navigateur (gère UTC+1/+2). */
function fmtTs(ts) {
  const d = new Date(ts);
  if (isNaN(d)) return ts;
  const utc = d.toISOString().slice(0, 19).replace('T', ' ') + ' UTC';
  return d.toLocaleString(undefined, { hour12: false }) + '  (' + utc + ')';
}

function drawFeatures(features) {
  clearTrace();
  const pts = features
    .filter((f) => f.geometry && f.geometry.type === 'Point' && Array.isArray(f.geometry.coordinates))
    .map((f) => ({ f, lon: f.geometry.coordinates[0], lat: f.geometry.coordinates[1], ts: f.properties?.timestamp || '' }))
    .sort((a, b) => a.ts.localeCompare(b.ts));
  if (!pts.length) return;

  traceLayer = L.layerGroup();
  const latlngs = pts.map((p) => [p.lat, p.lon]);
  L.polyline(latlngs, { color: '#3b82f6', weight: 4, opacity: 0.8 }).addTo(traceLayer);
  for (const p of pts) {
    L.circleMarker([p.lat, p.lon], { radius: 4, color: '#1d4ed8', fillOpacity: 0.9 })
      .bindTooltip(p.ts ? fmtTs(p.ts) : '', { direction: 'top', offset: [0, -6] })
      .addTo(traceLayer);
  }
  const last = pts[pts.length - 1];
  const acc = last.f.properties?.accuracy_m;
  const marker = L.marker([last.lat, last.lon]).addTo(traceLayer);
  marker.bindPopup(`<b>Position courante</b><br>${fmtTs(last.ts)}` + (acc ? `<br>précision ±${Math.round(acc)} m` : ''));
  if (acc) L.circle([last.lat, last.lon], { radius: acc, color: '#3b82f6', opacity: 0.3, fillOpacity: 0.05 }).addTo(traceLayer);
  traceLayer.addTo(map);
  map.fitBounds(L.polyline(latlngs).getBounds().pad(0.2));
}

/* ---------- déverrouillage ---------- */

async function unlock() {
  const pass = $('passphrase').value;
  if (!pass) return;
  $('unlockBtn').disabled = true;
  try {
    // cherche keystore.sealed dans tout l'arbre (solo d'abord)
    const sealed = findFile(scanData.tree, 'keystore.sealed');
    if (!sealed) throw new Error('keystore.sealed introuvable dans ' + scanData.root + ' — exportez-le depuis l\'app Android (Paramètres)');
    const bytes = await fetchFile(sealed.path);
    sealedTrace = traceFeatures(await unsealKeystore(bytes, pass));
    passphrase = pass;   // en mémoire seulement : permet la mise à jour auto
    sealedMtime = sealed.mtime;
    setStatus(`Déverrouillé ✔ — ${sealedTrace.length} point(s) dans la trace scellée (${sealed.path})`, 'ok');
    drawFeatures(sealedTrace);
  } catch (e) {
    setStatus('Échec du déverrouillage : ' + e.message, 'err');
  } finally {
    $('unlockBtn').disabled = false;
  }
}

function findFile(node, name) {
  if (node.type === 'file' && node.name === name) return node;
  for (const c of node.children || []) {
    const r = findFile(c, name);
    if (r) return r;
  }
  return null;
}

/* ---------- import GeoJSON en clair ---------- */

async function importGeojson(file) {
  const text = await file.text();
  const j = JSON.parse(text);
  const features = j.type === 'FeatureCollection' ? j.features : j.type === 'Feature' ? [j] : [];
  drawFeatures(features);
  setStatus(`${features.length} point(s) importé(s) depuis ${file.name}`, 'ok');
}

/* ---------- divers ---------- */

function setStatus(msg, cls) {
  const s = $('unlockStatus');
  s.textContent = msg;
  s.className = 'status ' + (cls || '');
}

$('unlockBtn').onclick = unlock;
$('refreshBtn').onclick = refreshScan;
$('geojsonFile').onchange = (e) => e.target.files[0] && importGeojson(e.target.files[0]);

refreshScan();
setInterval(refreshScan, 30000);
