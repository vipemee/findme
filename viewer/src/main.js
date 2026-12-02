/**
 * FindMe Viewer — UI logic.
 * Scans the local server API, decrypts (if unlocked) the MLS blobs
 * in pos/ and hist/, and displays the trace + current position on an OSM map.
 */
import { unsealKeystore, traceSets } from './decrypt.js';

const $ = (id) => document.getElementById(id);
const map = L.map('map').setView([48.8566, 2.3522], 5);
L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
  maxZoom: 19,
  attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>',
}).addTo(map);

// When the user pans/zooms the map they take over: no more auto-recentering.
map.on('dragstart zoomstart', () => { followPosition = false; updateFollowBtn(); });
function updateFollowBtn() {
  const b = $('followBtn');
  if (b) b.classList.toggle('on', followPosition);
}

let traceLayer = null;   // polyline + marqueurs
let sealedSets = null;   // {filtered, raw} decrypted from keystore.sealed
let passphrase = null;   // entered passphrase (kept in memory only)
let sealedMtime = null;  // mtime of the already-decrypted keystore.sealed
let followPosition = true; // auto-recenter on the latest position (disabled if the user moves the map)
let scanData = null;
let activeStore = null;  // path of the selected folder (solo/… or <groupId>/…)

/* ---------- scan ---------- */

async function refreshScan() {
  const r = await fetch('/api/scan');
  scanData = await r.json();
  $('rootPath').textContent = scanData.root;
  renderTree(scanData.tree);
  // Automatically re-decrypts the sealed trace if keystore.sealed changed
  // (the Android app re-seals it at each published position).
  if (passphrase) {
    const sealed = findFile(scanData.tree, 'keystore.sealed');
    if (sealed && sealed.mtime !== sealedMtime) {
      try {
        sealedSets = traceSets(await unsealKeystore(await fetchFile(sealed.path), passphrase));
        sealedMtime = sealed.mtime;
        drawTraceSets(sealedSets);
        setStatus(`Unlocked ✔ — trace ${sealedSets.filtered.length} pt(s), raw ${sealedSets.raw.length} pt(s) (updated ${fmtTs(sealedMtime)})`, 'ok');
      } catch (e) { setStatus('Unlock failed: ' + e.message, 'err'); }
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
    // A "store" = folder containing pos.bin or a pos/ subfolder + hist/
    if (depth === 1) {
      label.title = 'Click to show this folder on the map';
      label.onclick = () => selectStore(node.path);
    }
  } else {
    li.className = 'file';
    label.textContent = '📄 ' + node.name;
    const meta = document.createElement('span');
    meta.className = 'meta';
    meta.textContent = ` ${(node.size / 1024).toFixed(1)} KB · ${fmtTs(node.mtime)}`;
    label.appendChild(meta);
    if (node.name === 'keystore.sealed') label.insertAdjacentHTML('beforeend', '<span class="badge sealed">sealed</span>');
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

/* ---------- collect + decrypt ---------- */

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
  if (!sealedSets) {
    setStatus('Folder ' + storePath + ': MLS-encrypted blobs — sign in with your Murena password to read the trace.', 'err');
    return;
  }
  drawTraceSets(sealedSets);
  setStatus(`Trace ${sealedSets.filtered.length} pt(s) / raw ${sealedSets.raw.length} pt(s) from the sealed trace — folder ${storePath}`, 'ok');
}

function findNode(node, p) {
  if (node.path === p) return node;
  for (const c of node.children || []) {
    const r = findNode(c, p);
    if (r) return r;
  }
  return null;
}

/* ---------- map ---------- */

let rawLayerRef = null; // raw-measurements layer of the dual view
let stepPts = [];        // points currently browsable with ← → (the filtered trace)
let stepIdx = -1;
let stepMarker = null;   // map marker of the point selected with ← →

function clearTrace() {
  stopReplay();
  if (traceLayer) { map.removeLayer(traceLayer); traceLayer = null; }
  if (rawLayerRef) { map.removeLayer(rawLayerRef); rawLayerRef = null; }
  if (stepMarker) { map.removeLayer(stepMarker); stepMarker = null; }
  if (window._traceLayerControl) { map.removeControl(window._traceLayerControl); window._traceLayerControl = null; }
}

/* ---------- trace replay ---------- */

let replay = null; // { pts:[{lat,lon,t}], marker, raf, playing, idx, playStartWall, playStartTrace }

function stopReplay() {
  if (replay?.raf) cancelAnimationFrame(replay.raf);
  if (replay?.marker) { map.removeLayer(replay.marker); }
  replay = null;
  const pb = $('playBtn');
  if (pb) pb.textContent = '▶';
}

function startReplay(pts) {
  stopReplay();
  if (!pts.length) return;
  $('replayBar').hidden = false;
  const seek = $('seek');
  seek.max = String(pts.length - 1);
  seek.value = '0';
  const marker = L.circleMarker([pts[0].lat, pts[0].lon], { radius: 8, color: '#ef4444', fillColor: '#ef4444', fillOpacity: 1 });
  marker.addTo(map);
  replay = { pts, marker, raf: null, playing: false, pos: 0 };
  updateReplayLabel();
  $('playBtn').onclick = togglePlay;
  seek.oninput = () => { if (replay) { replay.pos = parseFloat(seek.value); updateReplayLabel(); drawReplayMarker(); } };
  $('speed').onchange = () => {};
}

function togglePlay() {
  if (!replay) return;
  replay.playing = !replay.playing;
  $('playBtn').textContent = replay.playing ? '⏸' : '▶';
  if (replay.playing) {
    if (replay.pos >= replay.pts.length - 1) replay.pos = 0; // boucle : on recommence
    replay.wallStart = performance.now();
    replay.traceStart = replay.pts[Math.floor(replay.pos)].t;
    const step = () => {
      if (!replay || !replay.playing) return;
      const speed = parseFloat($('speed').value);
      const t = replay.traceStart + (performance.now() - replay.wallStart) * speed;
      const pts = replay.pts;
      let i = 0;
      while (i < pts.length - 1 && pts[i + 1].t < t) i++;
      if (i >= pts.length - 1) { // end of the trace: pause on the last point
        replay.pos = pts.length - 1;
        replay.playing = false;
        $('playBtn').textContent = '▶';
        updateReplayLabel(); drawReplayMarker();
        return;
      }
      const a = pts[i], b = pts[i + 1];
      const f = b.t > a.t ? Math.min(1, Math.max(0, (t - a.t) / (b.t - a.t))) : 0;
      replay.pos = i + f;
      $('seek').value = String(Math.floor(replay.pos));
      updateReplayLabel(); drawReplayMarker();
      replay.raf = requestAnimationFrame(step);
    };
    replay.raf = requestAnimationFrame(step);
  }
}

function drawReplayMarker() {
  if (!replay) return;
  const pts = replay.pts;
  const i = Math.min(pts.length - 1, Math.floor(replay.pos));
  const j = Math.min(pts.length - 1, i + 1);
  const f = replay.pos - i;
  const lat = pts[i].lat + (pts[j].lat - pts[i].lat) * f;
  const lon = pts[i].lon + (pts[j].lon - pts[i].lon) * f;
  replay.marker.setLatLng([lat, lon]);
}

function updateReplayLabel() {
  if (!replay) return;
  const pts = replay.pts;
  const i = Math.min(pts.length - 1, Math.floor(replay.pos));
  $('replayTime').textContent = pts[i].ts ? fmtTs(pts[i].ts) : '';
}

/** Formats an ISO-8601 UTC timestamp in the browser's local time (handles UTC+1/+2). */
function fmtTs(ts) {
  const d = new Date(ts);
  if (isNaN(d)) return ts;
  const utc = d.toISOString().slice(0, 19).replace('T', ' ') + ' UTC';
  return d.toLocaleString(undefined, { hour12: false }) + '  (' + utc + ')';
}

/* ---------- keyboard step-through (← →) over the filtered trace ---------- */

function escHtml(s) {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

function toPtsLocal(features) {
  return (features || [])
    .filter((f) => f.geometry && f.geometry.type === 'Point' && Array.isArray(f.geometry.coordinates))
    .map((f) => ({ f, lon: f.geometry.coordinates[0], lat: f.geometry.coordinates[1], ts: f.properties?.timestamp || '', t: Date.parse(f.properties?.timestamp || '') || 0 }))
    .sort((a, b) => a.ts.localeCompare(b.ts));
}

/** Renders the GeoJSON text view: filtered trace as per-point blocks (highlightable), raw below. */
function renderGeojsonBrowsable(filtered, raw) {
  const el = $('geojsonRaw');
  const sec = $('geojsonSection');
  if (!el || !sec) return;
  sec.hidden = false;
  const blocks = (filtered || []).map((f, i) =>
    `<span class="gj-point" data-idx="${i}">${escHtml(JSON.stringify(f, null, 2))}</span>`);
  el.innerHTML =
    `<span class="gj-label">// filtered trace — ${(filtered || []).length} pt(s), step with ← →</span>\n` +
    `{\n  "type": "FeatureCollection",\n  "features": [\n${blocks.join(',\n')}\n  ]\n}\n\n` +
    `<span class="gj-label">// raw measurements — ${(raw || []).length} pt(s)</span>\n` +
    escHtml(JSON.stringify(raw || [], null, 2));
}

/** Moves the ← → cursor to point i: map marker + highlight + scroll in the GeoJSON view. */
function stepTo(i) {
  if (!stepPts.length || !map) return;
  stepIdx = Math.max(0, Math.min(stepPts.length - 1, i));
  const p = stepPts[stepIdx];
  if (stepMarker) { map.removeLayer(stepMarker); stepMarker = null; }
  stepMarker = L.circleMarker([p.lat, p.lon], { radius: 9, color: '#f59e0b', weight: 3, fillColor: '#f59e0b', fillOpacity: 0.9 })
    .addTo(map)
    .bindTooltip(`${stepIdx + 1}/${stepPts.length} — ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` ±${Math.round(p.f.properties.accuracy_m)} m` : ''), { direction: 'top' });
  document.querySelectorAll('.gj-point.active').forEach((e) => e.classList.remove('active'));
  const el = document.querySelector(`.gj-point[data-idx="${stepIdx}"]`);
  if (el) {
    el.classList.add('active');
    el.scrollIntoView({ block: 'center' });
  }
  setStatus(`Point ${stepIdx + 1}/${stepPts.length} — ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? `, accuracy ±${Math.round(p.f.properties.accuracy_m)} m` : ''), 'ok');
  map.setView([p.lat, p.lon], Math.max(map.getZoom(), 15));
}

document.addEventListener('keydown', (e) => {
  if (e.target && (e.target.tagName === 'INPUT' || e.target.tagName === 'TEXTAREA')) return;
  if (e.key === 'ArrowRight') { stepTo(stepIdx + 1); e.preventDefault(); }
  else if (e.key === 'ArrowLeft') { stepTo(stepIdx - 1); e.preventDefault(); }
});

function drawFeatures(features) {
  clearTrace();
  stepPts = toPtsLocal(features);
  renderGeojsonBrowsable(features, []);
  const pts = stepPts;
  if (!pts.length) return;
  startReplay(pts);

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
  marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy ±${Math.round(acc)} m` : ''));
  if (acc) L.circle([last.lat, last.lon], { radius: acc, color: '#3b82f6', opacity: 0.3, fillOpacity: 0.05 }).addTo(traceLayer);
  traceLayer.addTo(map);
  if (followPosition) {
    // Recenter on the current position at each new display, without changing the zoom
    // if the user is already zoomed in enough.
    const zoom = Math.max(map.getZoom(), 14);
    map.setView([last.lat, last.lon], zoom);
  } else {
    map.fitBounds(L.polyline(latlngs).getBounds().pad(0.2));
  }
}

/**
 * Draws BOTH histories from the sealed trace:
 *  - filtered (blue): the displayed trace, PositionPolicy applied in the app;
 *  - raw (orange): every measured point, unfiltered.
 * A Leaflet layer control (top right) toggles each. The GeoJSON text view shows both.
 */
function drawTraceSets(sets) {
  clearTrace();
  stepPts = toPtsLocal(sets.filtered);
  renderGeojsonBrowsable(sets.filtered, sets.raw);
  const filteredPts = stepPts;
  const rawPts = toPtsLocal(sets.raw);

  // Raw layer (drawn under the filtered one).
  const rawLayer = L.layerGroup();
  for (const p of rawPts) {
    L.circleMarker([p.lat, p.lon], { radius: 3, color: '#d97706', fillOpacity: 0.7 })
      .bindTooltip(`raw ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` ±${Math.round(p.f.properties.accuracy_m)} m` : ''), { direction: 'top', offset: [0, -6] })
      .addTo(rawLayer);
  }

  // Filtered layer: polyline + markers + current position (same as drawFeatures).
  const filteredLayer = L.layerGroup();
  if (filteredPts.length) {
    const latlngs = filteredPts.map((p) => [p.lat, p.lon]);
    L.polyline(latlngs, { color: '#3b82f6', weight: 4, opacity: 0.8 }).addTo(filteredLayer);
    for (const p of filteredPts) {
      L.circleMarker([p.lat, p.lon], { radius: 4, color: '#1d4ed8', fillOpacity: 0.9 })
        .bindTooltip(p.ts ? fmtTs(p.ts) : '', { direction: 'top', offset: [0, -6] })
        .addTo(filteredLayer);
    }
    const last = filteredPts[filteredPts.length - 1];
    const acc = last.f.properties?.accuracy_m;
    const marker = L.marker([last.lat, last.lon]).addTo(filteredLayer);
    marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy ±${Math.round(acc)} m` : ''));
    if (acc) L.circle([last.lat, last.lon], { radius: acc, color: '#3b82f6', opacity: 0.3, fillOpacity: 0.05 }).addTo(filteredLayer);
    if (followPosition) {
      const zoom = Math.max(map.getZoom(), 14);
      map.setView([last.lat, last.lon], zoom);
    } else {
      const all = [...latlngs, ...rawPts.map((p) => [p.lat, p.lon])];
      map.fitBounds(L.polyline(all).getBounds().pad(0.2));
    }
  }

  window._traceLayerControl = L.control.layers(null, {
    'Trace (filtered)': filteredLayer,
    'Raw measurements': rawLayer,
  }, { collapsed: false }).addTo(map);
  filteredLayer.addTo(map);
  rawLayer.addTo(map);
  traceLayer = filteredLayer;
  rawLayerRef = rawLayer;
  if (filteredPts.length) stepTo(filteredPts.length - 1); // ← → cursor starts on the latest point
}

/* ---------- unlock ---------- */

async function unlock() {
  const pass = $('passphrase').value;
  if (!pass) return;
  $('unlockBtn').disabled = true;
  try {
    // look for keystore.sealed in the whole tree (solo first)
    const sealed = findFile(scanData.tree, 'keystore.sealed');
    if (!sealed) throw new Error('keystore.sealed not found in ' + scanData.root + ' — export it from the Android app (Settings)');
    const bytes = await fetchFile(sealed.path);
    sealedSets = traceSets(await unsealKeystore(bytes, pass));
    passphrase = pass;   // in memory only: enables auto-update
    sealedMtime = sealed.mtime;
    setStatus(`Unlocked ✔ — trace ${sealedSets.filtered.length} pt(s), raw ${sealedSets.raw.length} pt(s) (${sealed.path})`, 'ok');
    drawTraceSets(sealedSets);
  } catch (e) {
    setStatus('Unlock failed: ' + e.message, 'err');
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

/* ---------- import plaintext GeoJSON ---------- */

async function importGeojson(file) {
  const text = await file.text();
  const j = JSON.parse(text);
  const features = j.type === 'FeatureCollection' ? j.features : j.type === 'Feature' ? [j] : [];
  drawFeatures(features);
  setStatus(`${features.length} point(s) imported from ${file.name}`, 'ok');
}

/**
 * Imports a diagnostic backup exported by the Android app (findme-backup-*.json,
 * share sheet): renders device, settings, location providers, events and log tail.
 */
async function importBackup(file) {
  const text = await file.text();
  let j;
  try { j = JSON.parse(text); } catch (e) {
    setStatus('Backup import failed: not valid JSON (' + e.message + ')', 'err');
    return;
  }
  if (!j || j.app?.name !== 'FindMe' || !j.exportedAt) {
    setStatus('Backup import failed: not a FindMe backup (missing app.name/exportedAt)', 'err');
    return;
  }
  const d = j.device || {};
  const s = j.settings || {};
  const providers = (j.locationProviders || []).map(p => `${p.name}${p.enabled ? ' (on)' : ' (off)'}`).join(', ');
  const events = j.events || [];
  const evLines = events.slice(-50).map(e => `  ${e.timestamp || e.ts || '?'} — ${e.type || e.event || JSON.stringify(e)}`);
  const log = j.diagnosticLog || '';
  const logTail = log ? log.split('\n').slice(-30).join('\n') : '(empty)';
  const report =
`FindMe backup — ${file.name}
app: ${j.app.name} ${j.app.version} (code ${j.app.versionCode}) — exported ${j.exportedAt}
device: ${d.manufacturer || '?'} ${d.model || '?'} (${d.device || '?'}, Android ${d.android || '?'} API ${d.sdkInt || '?'})
  cores: ${d.cores ?? '?'} · RAM: ${d.totalRamMb ?? '?'} MB · abi: ${d.abi || '?'}
sensors: ${j.sensors?.count ?? 0} (${(j.sensors?.names || []).slice(0, 8).join(', ')}${(j.sensors?.names || []).length > 8 ? ', …' : ''})
location providers: ${providers || '(none)'}
settings: retention=${s.retentionDays} j · vehicle=${s.intervalVehicle} · walking=${s.intervalWalking} · stopped=${s.intervalStopped}
  recordingActive=${s.recordingActive} · hasMurenaAccount=${s.hasMurenaAccount} · hasGroup=${s.hasGroup}
events: ${events.length} total (last 50 shown)
${evLines.join('\n') || '  (none)'}
diagnostic log (last 30 lines, ${log.length} chars total):
${logTail}`;
  const sec = $('backupSection');
  const pre = $('backupReport');
  if (sec && pre) { sec.hidden = false; pre.textContent = report; sec.open = true; }
  setStatus(`Backup imported: ${file.name} (${j.app.version}, ${events.length} events)`, 'ok');
}

/* ---------- misc ---------- */

function setStatus(msg, cls) {
  const s = $('unlockStatus');
  s.textContent = msg;
  s.className = 'status ' + (cls || '');
}

$('unlockBtn').onclick = unlock;
$('refreshBtn').onclick = refreshScan;
$('geojsonFile').onchange = (e) => e.target.files[0] && importGeojson(e.target.files[0]);
$('backupFile').onchange = (e) => e.target.files[0] && importBackup(e.target.files[0]);
$('followBtn').onclick = () => { followPosition = true; updateFollowBtn(); if (sealedSets) drawTraceSets(sealedSets); };

refreshScan();
setInterval(refreshScan, 30000);
