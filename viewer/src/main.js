/**
 * FindMe Viewer — UI logic.
 * Scans the local server API, decrypts (if unlocked) the MLS blobs
 * in pos/ and hist/, and displays the trace + current position on an OSM map.
 */
import { unsealKeystore, traceSets } from './decrypt.js';

const $ = (id) => document.getElementById(id);
const map = L.map('map').setView([48.8566, 2.3522], 5);

/* ---------- map legend (colors & statuses) ---------- */

function addLegend() {
  const c = L.control({ position: 'bottomleft' });
  c.onAdd = () => {
    const d = L.DomUtil.create('div', 'legend');
    d.innerHTML = `
      <b>Legend</b><br>
      <span class="sw" style="background:#0072B2"></span>Trace (filtered) — displayed points<br>
      <span class="sw" style="background:#E69F00"></span>Raw measurements — every fix<br>
      <span class="sw" style="background:#D55E00"></span>Rejected (filtered out)<br>
      <span class="sw" style="background:#009E73"></span>Manual refresh (GeoJSON highlight)<br>
      <span class="sw" style="background:#F0E442"></span>Selected point (← → / click)<br>
      <span class="sw" style="border:2px solid #0072B2;background:transparent;border-radius:50%"></span>Accuracy circle (± m)<br>
      📍 Current position`;
    return d;
  };
  c.addTo(map);
}
addLegend();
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
let stepCircle = null;   // accuracy circle of the selected point
let manualTs = new Set(); // timestamps of manual refreshes (from backup events)

function clearTrace() {
  stopReplay();
  if (traceLayer) { map.removeLayer(traceLayer); traceLayer = null; }
  if (rawLayerRef) { map.removeLayer(rawLayerRef); rawLayerRef = null; }
  if (window._rejectedLayer) { map.removeLayer(window._rejectedLayer); window._rejectedLayer = null; }
  if (stepMarker) { map.removeLayer(stepMarker); stepMarker = null; }
  if (stepCircle) { map.removeLayer(stepCircle); stepCircle = null; }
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

/** Is this point timestamp close to a manual-refresh event? (events carry the request ts) */
function isManual(ts) {
  if (!ts || !manualTs.size) return false;
  const t = Date.parse(ts);
  for (const m of manualTs) { if (Math.abs(t - m) <= 30000) return true; }
  return false;
}

/** Renders the GeoJSON text view: filtered + raw traces as per-point blocks (highlightable). */
function renderGeojsonBrowsable(filtered, raw) {
  const el = $('geojsonRaw');
  const sec = $('geojsonSection');
  if (!el || !sec) return;
  sec.hidden = false;
  const filteredTs = new Set((filtered || []).map((f) => f.properties?.timestamp || ''));
  const cls = (ts, rejected) => rejected ? 'gj-point raw-pt rejected' : (isManual(ts) ? 'gj-point manual' : 'gj-point');
  const fBlocks = (filtered || []).map((f, i) => {
    const ts = f.properties?.timestamp || '';
    return `<span class="${cls(ts, false)}" data-idx="${i}">${escHtml(JSON.stringify(f, null, 2))}</span>`;
  });
  const rBlocks = (raw || []).map((f, i) => {
    const ts = f.properties?.timestamp || '';
    return `<span class="${cls(ts, !filteredTs.has(ts))}" data-ridx="${i}">${escHtml(JSON.stringify(f, null, 2))}</span>`;
  });
  el.innerHTML =
    `<span class="gj-label">// filtered trace — ${(filtered || []).length} pt(s), step with ← → (click a map point to jump here)</span>\n` +
    `{\n  "type": "FeatureCollection",\n  "features": [\n${fBlocks.join(',\n')}\n  ]\n}\n\n` +
    `<span class="gj-label">// raw measurements — ${(raw || []).length} pt(s) (includes rejected points)</span>\n` +
    `[\n${rBlocks.join(',\n')}\n]`;
}

/** Highlights a raw point in the GeoJSON view and moves the map to it. */
function selectRaw(i) {
  const rawPts = toPtsLocal(lastRawFeatures || []);
  if (!rawPts.length || !map) return;
  const idx = Math.max(0, Math.min(rawPts.length - 1, i));
  const p = rawPts[idx];
  document.querySelectorAll('.gj-point.active').forEach((e) => e.classList.remove('active'));
  const el = document.querySelector(`.gj-point[data-ridx="${idx}"]`);
  if (el) { el.classList.add('active'); el.scrollIntoView({ block: 'center' }); }
  if (stepMarker) { map.removeLayer(stepMarker); stepMarker = null; }
  const rejected = !stepPts.some((q) => q.ts === p.ts);
  stepMarker = L.circleMarker([p.lat, p.lon], { radius: 9, color: '#111', weight: 3, fillColor: rejected ? '#D55E00' : '#F0E442', fillOpacity: 0.95 })
    .addTo(map)
    .bindTooltip(`${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` ±${Math.round(p.f.properties.accuracy_m)} m` : '') + (rejected ? ' — REJECTED by the filter' : ''), { direction: 'top' });
  if (stepCircle) { map.removeLayer(stepCircle); stepCircle = null; }
  const acc = p.f.properties?.accuracy_m;
  if (acc) {
    stepCircle = L.circle([p.lat, p.lon], { radius: acc, color: rejected ? '#D55E00' : '#F0E442', opacity: 0.5, fillOpacity: 0.08 }).addTo(map);
  }
  setStatus(`Raw point ${idx + 1}/${rawPts.length} — ${fmtTs(p.ts)}` + (rejected ? ' — rejected by the filter (not in the filtered trace)' : ' — kept in the filtered trace'), rejected ? 'err' : 'ok');
  map.setView([p.lat, p.lon], zoomForAccuracy(p.f.properties?.accuracy_m, p.lat));
}

/** Zoom level at which an accuracy circle of `acc` meters fills a good part of the viewport. */
function zoomForAccuracy(accM, lat) {
  if (!accM || accM <= 0) return 17;
  // meters per pixel at zoom z ≈ 156543 * cos(lat) / 2^z ; want 2*acc m over ~40% of a 1200 px map
  const targetMpp = (2 * accM) / 480;
  const z = Math.log2((156543.03392 * Math.cos((lat * Math.PI) / 180)) / targetMpp);
  return Math.max(14, Math.min(19, Math.round(z)));
}

/** Moves the ← → cursor to point i: map marker + highlight + scroll in the GeoJSON view. */
function stepTo(i) {
  if (!stepPts.length || !map) return;
  stepIdx = Math.max(0, Math.min(stepPts.length - 1, i));
  const p = stepPts[stepIdx];
  if (stepMarker) { map.removeLayer(stepMarker); stepMarker = null; }
  stepMarker = L.circleMarker([p.lat, p.lon], { radius: 9, color: '#111', weight: 3, fillColor: '#F0E442', fillOpacity: 0.95 })
    .addTo(map)
    .bindTooltip(`${stepIdx + 1}/${stepPts.length} — ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` ±${Math.round(p.f.properties.accuracy_m)} m` : ''), { direction: 'top' });
  // Accuracy circle of the selected point.
  if (stepCircle) { map.removeLayer(stepCircle); stepCircle = null; }
  const acc = p.f.properties?.accuracy_m;
  if (acc) {
    stepCircle = L.circle([p.lat, p.lon], { radius: acc, color: '#F0E442', opacity: 0.5, fillOpacity: 0.08 }).addTo(map);
  }
  document.querySelectorAll('.gj-point.active').forEach((e) => e.classList.remove('active'));
  const el = document.querySelector(`.gj-point[data-idx="${stepIdx}"]`);
  if (el) {
    el.classList.add('active');
    el.scrollIntoView({ block: 'center' });
  }
  setStatus(`Point ${stepIdx + 1}/${stepPts.length} — ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? `, accuracy ±${Math.round(p.f.properties.accuracy_m)} m` : ''), 'ok');
  map.setView([p.lat, p.lon], zoomForAccuracy(p.f.properties?.accuracy_m, p.lat));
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
  L.polyline(latlngs, { color: '#0072B2', weight: 4, opacity: 0.8 }).addTo(traceLayer);
  for (const p of pts) {
    L.circleMarker([p.lat, p.lon], { radius: 4, color: '#005A8C', fillOpacity: 0.9 })
      .bindTooltip(p.ts ? fmtTs(p.ts) : '', { direction: 'top', offset: [0, -6] })
      .addTo(traceLayer);
  }
  const last = pts[pts.length - 1];
  const acc = last.f.properties?.accuracy_m;
  const marker = L.marker([last.lat, last.lon]).addTo(traceLayer);
  marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy ±${Math.round(acc)} m` : ''));
  if (acc) L.circle([last.lat, last.lon], { radius: acc, color: '#0072B2', opacity: 0.3, fillOpacity: 0.05 }).addTo(traceLayer);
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
let lastRawFeatures = []; // raw features of the current view (for click → GeoJSON highlight)

function drawTraceSets(sets) {
  clearTrace();
  stepPts = toPtsLocal(sets.filtered);
  lastRawFeatures = sets.raw || [];
  renderGeojsonBrowsable(sets.filtered, sets.raw);
  renderTiming(stepPts);
  const filteredPts = stepPts;
  const rawPts = toPtsLocal(sets.raw);
  const filteredTs = new Set(filteredPts.map((p) => p.ts));

  // Raw layer (drawn under the filtered one); click → highlight in the GeoJSON view.
  const rawLayer = L.layerGroup();
  rawPts.forEach((p, i) => {
    L.circleMarker([p.lat, p.lon], { radius: 3, color: '#E69F00', fillOpacity: 0.7 })
      .bindTooltip(`raw ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` ±${Math.round(p.f.properties.accuracy_m)} m` : ''), { direction: 'top', offset: [0, -6] })
      .on('click', () => selectRaw(i))
      .addTo(rawLayer);
  });

  // Rejected layer: raw points NOT in the filtered trace (discarded by the accuracy filter).
  const rejectedLayer = L.layerGroup();
  rawPts.forEach((p) => {
    if (!filteredTs.has(p.ts)) {
      L.circleMarker([p.lat, p.lon], { radius: 6, color: '#fff', weight: 2, fillColor: '#D55E00', fillOpacity: 0.9 })
        .bindTooltip(`rejected ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` ±${Math.round(p.f.properties.accuracy_m)} m` : ''), { direction: 'top', offset: [0, -6] })
        .addTo(rejectedLayer);
    }
  });

  // Filtered layer: polyline + markers + current position; click → ← → cursor + GeoJSON highlight.
  const filteredLayer = L.layerGroup();
  if (filteredPts.length) {
    const latlngs = filteredPts.map((p) => [p.lat, p.lon]);
    L.polyline(latlngs, { color: '#0072B2', weight: 4, opacity: 0.8 }).addTo(filteredLayer);
    filteredPts.forEach((p, i) => {
      L.circleMarker([p.lat, p.lon], { radius: 4, color: '#005A8C', fillOpacity: 0.9 })
        .bindTooltip(p.ts ? fmtTs(p.ts) : '', { direction: 'top', offset: [0, -6] })
        .on('click', () => stepTo(i))
        .addTo(filteredLayer);
    });
    const last = filteredPts[filteredPts.length - 1];
    const acc = last.f.properties?.accuracy_m;
    const marker = L.marker([last.lat, last.lon]).addTo(filteredLayer);
    marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy ±${Math.round(acc)} m` : ''));
    if (acc) L.circle([last.lat, last.lon], { radius: acc, color: '#0072B2', opacity: 0.3, fillOpacity: 0.05 }).addTo(filteredLayer);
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
    'Rejected (filtered out)': rejectedLayer,
  }, { collapsed: false }).addTo(map);
  filteredLayer.addTo(map);
  rawLayer.addTo(map);
  rejectedLayer.addTo(map);
  traceLayer = filteredLayer;
  rawLayerRef = rawLayer;
  window._rejectedLayer = rejectedLayer;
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
  const events = j.events || [];
  // Manual refreshes: mark their timestamps so their points can be highlighted in the GeoJSON.
  manualTs = new Set(events.filter((e) => (e.type || e.event) === 'manual_refresh')
    .map((e) => Date.parse(e.ts || e.timestamp || '')).filter((t) => !isNaN(t)));
  backups[file.name] = j;
  refreshBackupSelectors();
  renderAnalysis(file.name);
  if (Object.keys(backups).length >= 2) renderCompare();
  // If the backup contains a trace (opt-in category in the app), display it on the map.
  const filtered = j.traceFiltered || [];
  const raw = j.traceRaw || [];
  if (filtered.length || raw.length) {
    drawTraceSets({ filtered, raw });
    setStatus(`Backup imported: ${file.name} — trace displayed (${filtered.length} filtered / ${raw.length} raw pts), ${events.length} events`, 'ok');
  } else {
    setStatus(`Backup imported: ${file.name} (${j.app.version}, ${events.length} events) — no trace in this export`, 'ok');
  }
}

/* ---------- sidebar tabs: Import vs Murena account ---------- */

function setupTabs() {
  const ti = $('tabImport'); const tm = $('tabMurena');
  const vi = $('viewImport'); const vm = $('viewMurena');
  if (!ti || !tm || !vi || !vm) return;
  ti.onclick = () => {
    ti.classList.add('on'); tm.classList.remove('on');
    vi.hidden = false; vm.hidden = true;
  };
  tm.onclick = () => {
    tm.classList.add('on'); ti.classList.remove('on');
    vm.hidden = false; vi.hidden = true;
  };
}

/**
 * Timing analysis of the displayed (filtered) trace: delta-time stats vs the expected
 * interval, and the list of gaps (e.g. device did not wake up → straight line on the map).
 */
function renderTiming(pts) {
  const sec = $('timingSection'), pre = $('timingReport');
  if (!sec || !pre) return;
  if (!pts || pts.length < 2) { sec.hidden = true; return; }
  sec.hidden = false;
  const dts = [];
  for (let i = 1; i < pts.length; i++) {
    const dt = (pts[i].t - pts[i - 1].t) / 1000;
    if (dt > 0) dts.push(dt);
  }
  dts.sort((a, b) => a - b);
  const q = (p) => dts.length ? dts[Math.min(dts.length - 1, Math.floor(dts.length * p))] : 0;
  const mean = dts.length ? dts.reduce((a, b) => a + b, 0) / dts.length : 0;
  const gaps = [];
  for (let i = 1; i < pts.length; i++) {
    const dt = (pts[i].t - pts[i - 1].t) / 1000;
    if (dt > 300) gaps.push({ from: pts[i - 1].ts, to: pts[i].ts, dt });
  }
  gaps.sort((a, b) => b.dt - a.dt);
  const fmt = (s) => s >= 60 ? `${Math.floor(s / 60)} min ${Math.round(s % 60)} s` : `${Math.round(s)} s`;
  pre.textContent =
`Timing — ${pts.length} filtered points, ${dts.length} intervals
Δt: min ${fmt(q(0))} · p50 ${fmt(q(0.5))} · p90 ${fmt(q(0.9))} · max ${fmt(q(1))} · mean ${fmt(mean)}
(gaps > 5 min mean the device did not record/wake during that period)
gaps > 5 min: ${gaps.length}${gaps.length ? '\n' + gaps.slice(0, 10).map(g => `  ${fmt(g.dt)}  ${g.from} → ${g.to}`).join('\n') : ''}`;
}

/* ---------- backup analysis & comparison ---------- */

const backups = {}; // file name -> parsed backup JSON

/** Derives metrics from a backup that explain FindMe's observed behavior. */
function analyzeBackup(j) {
  const log = j.diagnosticLog || '';
  const lines = log.split('\n');
  const fix = { count: 0, sumMs: 0, maxMs: 0, sumAcc: 0, accCount: 0, byProvider: {} };
  const reused = { count: 0, sumAge: 0, maxAge: 0 };
  let offline = 0, daemon = 0, errors = 0;
  for (const ln of lines) {
    let m = ln.match(/fresh (?:fused )?fix in (\d+) ms, provider=(\w+), accuracy=(-?[\d.]+) m/);
    if (m) {
      const ms = +m[1], prov = m[2], acc = +m[3];
      fix.count++; fix.sumMs += ms; fix.maxMs = Math.max(fix.maxMs, ms);
      if (acc >= 0) { fix.sumAcc += acc; fix.accCount++; }
      fix.byProvider[prov] = (fix.byProvider[prov] || 0) + 1;
      continue;
    }
    m = ln.match(/reused (?:fused )?last known \(age (\d+) s\)|fallback to last known \(age (\d+) s\)/);
    if (m) {
      const age = +(m[1] || m[2]);
      reused.count++; reused.sumAge += age; reused.maxAge = Math.max(reused.maxAge, age);
      continue;
    }
    if (/cycle error \(position queued\)/.test(ln)) offline++;
    if (/daemon: position published/.test(ln)) daemon++;
    if (/error|erreur/i.test(ln)) errors++;
  }
  const events = j.events || [];
  const evByType = {};
  for (const e of events) {
    const t = e.type || e.event || 'unknown';
    evByType[t] = (evByType[t] || 0) + 1;
  }
  const sensorNames = (j.sensors?.names || []).map(s => String(s).toLowerCase());
  const hasAccel = sensorNames.some(s => s.includes('accelerometer') || s.includes('acceleration'));
  const providers = (j.locationProviders || []);
  const gpsOn = providers.some(p => /gps/.test(p.name) && p.enabled);
  const netOn = providers.some(p => /network/.test(p.name) && p.enabled);
  return {
    app: j.app, exportedAt: j.exportedAt, device: j.device || {}, settings: j.settings || {},
    fix, reused, offline, daemon, errors, evByType, eventCount: events.length,
    sensorCount: j.sensors?.count ?? 0, hasAccel, gpsOn, netOn,
  };
}

function fmtMs(x) { return x >= 1000 ? (x / 1000).toFixed(1) + ' s' : Math.round(x) + ' ms'; }

/** Human-readable analysis: what the backup implies for FindMe results. */
/** Switches the main area between Map / Backup analysis / Compare views. */
function showView(v) {
  const mapWrap = $('mapWrap'), rv = $('reportView'), cv = $('compareView');
  const bMap = $('viewMap'), bAna = $('viewAnalysis'), bCmp = $('viewCompare');
  if (!mapWrap || !rv || !cv) return;
  mapWrap.hidden = v !== 'map';
  rv.hidden = v !== 'analysis';
  cv.hidden = v !== 'compare';
  bMap && bMap.classList.toggle('on', v === 'map');
  bAna && bAna.classList.toggle('on', v === 'analysis');
  bCmp && bCmp.classList.toggle('on', v === 'compare');
  if (v === 'map' && map) setTimeout(() => map.invalidateSize(), 50);
}

function setupViewTabs() {
  $('viewMap') && ($('viewMap').onclick = () => showView('map'));
  $('viewAnalysis') && ($('viewAnalysis').onclick = () => showView('analysis'));
  $('viewCompare') && ($('viewCompare').onclick = () => showView('compare'));
}

const kv = (k, v) => `<div><b>${escHtml(k)}</b></div><div>${escHtml(String(v))}</div>`;

function renderAnalysis(name) {
  const j = backups[name];
  const rv = $('reportView');
  if (!j || !rv) return;
  const a = analyzeBackup(j);
  const avgFix = a.fix.count ? a.fix.sumMs / a.fix.count : 0;
  const avgAcc = a.fix.accCount ? a.fix.sumAcc / a.fix.accCount : 0;
  const avgReuse = a.reused.count ? a.reused.sumAge / a.reused.count : 0;
  const reusePct = (a.fix.count + a.reused.count) ? Math.round(100 * a.reused.count / (a.fix.count + a.reused.count)) : 0;
  const implications = [];
  if (avgFix > 5000) implications.push(`Slow fixes (avg ${fmtMs(avgFix)}): the map updates late after each refresh.`);
  if (reusePct > 30) implications.push(`${reusePct}% of positions are reused last-known (avg age ${Math.round(avgReuse)} s): markers can lag behind the real position.`);
  if (avgAcc > 100) implications.push(`Low accuracy (avg ±${Math.round(avgAcc)} m): wide uncertainty circles, noisy trace.`);
  if (!a.gpsOn && a.netOn) implications.push('GPS off: network-only fixes → accuracy of several km at cold start.');
  if (!a.hasAccel) implications.push('No accelerometer: movement detection falls back to GPS speed only → coarser adaptive intervals.');
  if (a.offline > 0) implications.push(`${a.offline} offline cycle(s): positions were queued locally and sent later (possible gaps).`);
  if (a.daemon > 0) implications.push(`${a.daemon} daemon publish(es): recording worked with the app closed.`);
  if (a.errors > 0) implications.push(`${a.errors} error line(s) in the log.`);
  if (a.settings.recordingActive === false) implications.push('Recording was OFF at export time.');
  const provStr = Object.entries(a.fix.byProvider).map(([p, c]) => `${p}: ${c}`).join(', ') || 'none';
  rv.innerHTML = `
    <h2>📋 Backup analysis — ${escHtml(name)}</h2>
    <div class="card"><h3>Device &amp; app</h3><div class="kv">
      ${kv('App', `${a.app?.name || 'FindMe'} ${a.app?.version || '?'} (build ${a.app?.versionCode ?? '?'})`)}
      ${kv('Exported at', a.exportedAt)}
      ${kv('Phone', `${a.device.manufacturer || '?'} ${a.device.model || '?'} — Android ${a.device.android || '?'} (API ${a.device.sdkInt ?? '?'})`)}
      ${kv('Performance', `${a.device.totalRamMb ?? '?'} MB RAM · ${a.device.cores ?? '?'} cores · ${a.sensorCount} sensors · accelerometer ${a.hasAccel ? 'yes' : 'NO'}`)}
      ${kv('Location providers', `GPS ${a.gpsOn ? 'on' : 'OFF'} · network ${a.netOn ? 'on' : 'OFF'}`)}
    </div></div>
    <div class="card"><h3>Measured positions (from the diagnostic log)</h3><div class="kv">
      ${kv('Fresh fixes', `${a.fix.count} — avg latency ${fmtMs(avgFix)} (max ${fmtMs(a.fix.maxMs)}), avg accuracy ±${Math.round(avgAcc)} m`)}
      ${kv('Fix providers', provStr)}
      ${kv('Reused last-known', `${a.reused.count} (avg age ${Math.round(avgReuse)} s, max ${a.reused.maxAge} s)`)}
      ${kv('Offline cycles / daemon / errors', `${a.offline} / ${a.daemon} / ${a.errors}`)}
      ${kv('Events', `${a.eventCount} (${Object.entries(a.evByType).map(([t, c]) => `${t}×${c}`).join(', ') || 'none'})`)}
    </div></div>
    <div class="card"><h3>App settings at export</h3><div class="kv">
      ${kv('Retention', `${a.settings.retentionDays} days`)}
      ${kv('Refresh intervals', `vehicle ${a.settings.intervalVehicle} · walking ${a.settings.intervalWalking} · stopped ${a.settings.intervalStopped}`)}
      ${kv('Recording active', a.settings.recordingActive)}
    </div></div>
    <div class="card implications"><h3>→ What this means for FindMe results</h3><ul>
      ${implications.length ? implications.map(s => `<li>${escHtml(s)}</li>`).join('') : '<li>Nothing abnormal detected.</li>'}
    </ul></div>`;
  showView('analysis');
}

function refreshBackupSelectors() {
  const names = Object.keys(backups);
  for (const id of ['backupSelect', 'refSelect']) {
    const sel = $(id);
    if (!sel) continue;
    sel.innerHTML = names.map(n => `<option>${escHtml(n)}</option>`).join('');
  }
  if (names.length >= 2 && $('refSelect')) $('refSelect').value = names[0]; // first import = reference (dev phone)
  if (names.length && $('backupSelect')) $('backupSelect').value = names[names.length - 1];
}

/** Side-by-side HTML comparison of a backup vs the reference phone (dev phone). */
function renderCompare() {
  const refName = $('refSelect')?.value;
  const cmpName = $('backupSelect')?.value;
  const host = $('compareTable');
  if (!host || !refName || !cmpName || !backups[refName] || !backups[cmpName]) return;
  const r = analyzeBackup(backups[refName]);
  const c = analyzeBackup(backups[cmpName]);
  const avgFix = a => a.fix.count ? a.fix.sumMs / a.fix.count : 0;
  const avgAcc = a => a.fix.accCount ? Math.round(a.fix.sumAcc / a.fix.accCount) : 0;
  const row = (label, rv, cv) => {
    const diff = String(rv) !== String(cv);
    return `<tr><td>${escHtml(label)}</td><td class="${diff ? 'diff' : ''}">${escHtml(String(rv))}</td><td class="${diff ? 'diff' : ''}">${escHtml(String(cv))}</td></tr>`;
  };
  host.innerHTML = `
    <h2>⚖️ Compare: ${escHtml(refName)} (reference) vs ${escHtml(cmpName)}</h2>
    <p class="hint">Cells highlighted in yellow differ between the two phones — these are the likely causes of different FindMe behavior.</p>
    <table class="cmp">
      <tr><th>Metric</th><th>Reference (${escHtml(refName)})</th><th>Compared (${escHtml(cmpName)})</th></tr>
      ${row('App version', r.app?.version, c.app?.version)}
      ${row('Device', `${r.device.manufacturer} ${r.device.model}`, `${c.device.manufacturer} ${c.device.model}`)}
      ${row('Android / API', `${r.device.android}/${r.device.sdkInt}`, `${c.device.android}/${c.device.sdkInt}`)}
      ${row('RAM (MB)', r.device.totalRamMb, c.device.totalRamMb)}
      ${row('CPU cores', r.device.cores, c.device.cores)}
      ${row('Sensors', r.sensorCount, c.sensorCount)}
      ${row('Accelerometer', r.hasAccel, c.hasAccel)}
      ${row('GPS provider on', r.gpsOn, c.gpsOn)}
      ${row('Fresh fixes', r.fix.count, c.fix.count)}
      ${row('Avg fix latency', fmtMs(avgFix(r)), fmtMs(avgFix(c)))}
      ${row('Avg accuracy (m)', avgAcc(r), avgAcc(c))}
      ${row('Reused last-known', r.reused.count, c.reused.count)}
      ${row('Offline cycles', r.offline, c.offline)}
      ${row('Daemon publishes', r.daemon, c.daemon)}
      ${row('Log errors', r.errors, c.errors)}
      ${row('Events', r.eventCount, c.eventCount)}
      ${row('Retention (days)', r.settings.retentionDays, c.settings.retentionDays)}
      ${row('Intervals vehicle/walk/stop', `${r.settings.intervalVehicle}/${r.settings.intervalWalking}/${r.settings.intervalStopped}`, `${c.settings.intervalVehicle}/${c.settings.intervalWalking}/${c.settings.intervalStopped}`)}
    </table>`;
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
setupTabs();
setupViewTabs();
$('backupSelect').onchange = () => { renderAnalysis($('backupSelect').value); renderCompare(); };
$('refSelect').onchange = () => renderCompare();
$('followBtn').onclick = () => { followPosition = true; updateFollowBtn(); if (sealedSets) drawTraceSets(sealedSets); };

refreshScan();
setInterval(refreshScan, 30000);
