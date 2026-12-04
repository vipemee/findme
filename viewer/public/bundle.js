(() => {
  // src/decrypt.js
  var MAGIC = "FNDMKEY1";
  var PBKDF2_ITERATIONS = 6e5;
  function toU8(x) {
    return x instanceof Uint8Array ? x : new Uint8Array(x);
  }
  async function unsealKeystore(sealedBytes, passphrase2) {
    const buf = toU8(sealedBytes);
    const magic = new TextDecoder().decode(buf.slice(0, 8));
    if (magic !== MAGIC)
      throw new Error("Unknown sealed key format (magic)");
    const salt = buf.slice(8, 24);
    const iv = buf.slice(24, 36);
    const ciphertext = buf.slice(36);
    const keyMaterial = await crypto.subtle.importKey(
      "raw",
      new TextEncoder().encode(passphrase2),
      "PBKDF2",
      false,
      ["deriveKey"]
    );
    const key = await crypto.subtle.deriveKey(
      { name: "PBKDF2", salt, iterations: PBKDF2_ITERATIONS, hash: "SHA-256" },
      keyMaterial,
      { name: "AES-GCM", length: 256 },
      false,
      ["decrypt"]
    );
    let plain;
    try {
      plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv }, key, ciphertext);
    } catch (e) {
      throw new Error("Wrong passphrase. If you recently changed your Murena password, the sealed trace may still use the old one \u2014 reset it in the FindMe app (Settings \u2192 Reset webapp passphrase) and it will be re-sealed at the next position.");
    }
    const text = new TextDecoder().decode(plain);
    try {
      return JSON.parse(text);
    } catch (e) {
      throw new Error("Non-JSON content \u2014 old format (raw MLS state). Re-export the sealed key from the up-to-date Android app (Settings).");
    }
  }
  function traceSets(envelope) {
    if (!envelope || envelope.kind !== "findme-trace") {
      throw new Error("Enveloppe inconnue (kind=" + (envelope && envelope.kind) + ")");
    }
    if (Array.isArray(envelope.filtered) && Array.isArray(envelope.raw)) {
      return { filtered: envelope.filtered, raw: envelope.raw };
    }
    if (Array.isArray(envelope.features)) {
      return { filtered: envelope.features, raw: envelope.features };
    }
    throw new Error("Enveloppe inconnue (pas de features)");
  }

  // src/main.js
  var $ = (id) => document.getElementById(id);
  var map = L.map("map").setView([48.8566, 2.3522], 5);
  function addLegend() {
    const c = L.control({ position: "bottomleft" });
    c.onAdd = () => {
      const d = L.DomUtil.create("div", "legend");
      d.innerHTML = `
      <b>Legend</b><br>
      <span class="sw" style="background:#0072B2"></span>Trace (filtered) \u2014 displayed points<br>
      <span class="sw" style="background:#E69F00"></span>Raw measurements \u2014 every fix<br>
      <span class="sw" style="background:#D55E00"></span>Rejected (filtered out)<br>
      <span class="sw" style="background:#009E73"></span>Manual refresh (GeoJSON highlight)<br>
      <span class="sw" style="background:#F0E442"></span>Selected point (\u2190 \u2192 / click)<br>
      <span class="sw" style="border:2px solid #0072B2;background:transparent;border-radius:50%"></span>Accuracy circle (\xB1 m)<br>
      \u{1F4CD} Current position`;
      return d;
    };
    c.addTo(map);
  }
  addLegend();
  L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
    maxZoom: 19,
    attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>'
  }).addTo(map);
  map.on("dragstart zoomstart", () => {
    followPosition = false;
    updateFollowBtn();
  });
  function updateFollowBtn() {
    const b = $("followBtn");
    if (b)
      b.classList.toggle("on", followPosition);
  }
  var traceLayer = null;
  var sealedSets = null;
  var passphrase = null;
  var sealedMtime = null;
  var followPosition = true;
  var scanData = null;
  var activeStore = null;
  async function refreshScan() {
    const r = await fetch("/api/scan");
    scanData = await r.json();
    $("rootPath").textContent = scanData.root;
    renderTree(scanData.tree);
    if (passphrase) {
      const sealed = findFile(scanData.tree, "keystore.sealed");
      if (sealed && sealed.mtime !== sealedMtime) {
        try {
          sealedSets = traceSets(await unsealKeystore(await fetchFile(sealed.path), passphrase));
          sealedMtime = sealed.mtime;
          drawTraceSets(sealedSets);
          setStatus(`Unlocked \u2714 \u2014 trace ${sealedSets.filtered.length} pt(s), raw ${sealedSets.raw.length} pt(s) (updated ${fmtTs(sealedMtime)})`, "ok");
        } catch (e) {
          setStatus("Unlock failed: " + e.message, "err");
        }
      }
    }
    if (activeStore)
      await showStore(activeStore);
  }
  function renderTree(node) {
    const el = $("tree");
    el.innerHTML = "";
    el.appendChild(treeNode(node, 0));
  }
  function treeNode(node, depth) {
    const ul = document.createElement("ul");
    const li = document.createElement("li");
    const label = document.createElement("span");
    label.className = "label";
    if (node.type === "dir") {
      label.textContent = "\u{1F4C1} " + node.name;
      li.className = "dir";
      if (depth === 1) {
        label.title = "Click to show this folder on the map";
        label.onclick = () => selectStore(node.path);
      }
    } else {
      li.className = "file";
      label.textContent = "\u{1F4C4} " + node.name;
      const meta = document.createElement("span");
      meta.className = "meta";
      meta.textContent = ` ${(node.size / 1024).toFixed(1)} KB \xB7 ${fmtTs(node.mtime)}`;
      label.appendChild(meta);
      if (node.name === "keystore.sealed")
        label.insertAdjacentHTML("beforeend", '<span class="badge sealed">sealed</span>');
      else if (/\.bin$/.test(node.name))
        label.insertAdjacentHTML("beforeend", '<span class="badge enc">MLS</span>');
      if (typeof node.points === "number")
        label.insertAdjacentHTML("beforeend", `<span class="badge">${node.points} pts</span>`);
    }
    li.appendChild(label);
    if (node.children && node.children.length) {
      for (const c of node.children)
        li.appendChild(treeNode(c, depth + 1));
    }
    ul.appendChild(li);
    return ul;
  }
  function selectStore(p) {
    activeStore = p;
    document.querySelectorAll(".tree .label.active").forEach((e) => e.classList.remove("active"));
    showStore(p);
  }
  async function fetchFile(p) {
    const r = await fetch("/api/file?path=" + encodeURIComponent(p));
    if (!r.ok)
      throw new Error(p + " \u2192 HTTP " + r.status);
    return new Uint8Array(await r.arrayBuffer());
  }
  async function showStore(storePath) {
    if (!scanData)
      return;
    const storeNode = findNode(scanData.tree, storePath);
    if (!storeNode)
      return;
    if (!sealedSets) {
      setStatus("Folder " + storePath + ": MLS-encrypted blobs \u2014 sign in with your Murena password to read the trace.", "err");
      return;
    }
    drawTraceSets(sealedSets);
    setStatus(`Trace ${sealedSets.filtered.length} pt(s) / raw ${sealedSets.raw.length} pt(s) from the sealed trace \u2014 folder ${storePath}`, "ok");
  }
  function findNode(node, p) {
    if (node.path === p)
      return node;
    for (const c of node.children || []) {
      const r = findNode(c, p);
      if (r)
        return r;
    }
    return null;
  }
  var rawLayerRef = null;
  var stepPts = [];
  var stepIdx = -1;
  var stepMarker = null;
  var stepCircle = null;
  var manualTs = /* @__PURE__ */ new Set();
  function clearTrace() {
    stopReplay();
    if (traceLayer) {
      map.removeLayer(traceLayer);
      traceLayer = null;
    }
    if (rawLayerRef) {
      map.removeLayer(rawLayerRef);
      rawLayerRef = null;
    }
    if (window._rejectedLayer) {
      map.removeLayer(window._rejectedLayer);
      window._rejectedLayer = null;
    }
    if (stepMarker) {
      map.removeLayer(stepMarker);
      stepMarker = null;
    }
    if (stepCircle) {
      map.removeLayer(stepCircle);
      stepCircle = null;
    }
    if (window._traceLayerControl) {
      map.removeControl(window._traceLayerControl);
      window._traceLayerControl = null;
    }
  }
  var replay = null;
  function stopReplay() {
    if (replay?.raf)
      cancelAnimationFrame(replay.raf);
    if (replay?.marker) {
      map.removeLayer(replay.marker);
    }
    replay = null;
    const pb = $("playBtn");
    if (pb)
      pb.textContent = "\u25B6";
  }
  function startReplay(pts) {
    stopReplay();
    if (!pts.length)
      return;
    $("replayBar").hidden = false;
    const seek = $("seek");
    seek.max = String(pts.length - 1);
    seek.value = "0";
    const marker = L.circleMarker([pts[0].lat, pts[0].lon], { radius: 8, color: "#ef4444", fillColor: "#ef4444", fillOpacity: 1 });
    marker.addTo(map);
    replay = { pts, marker, raf: null, playing: false, pos: 0 };
    updateReplayLabel();
    $("playBtn").onclick = togglePlay;
    seek.oninput = () => {
      if (replay) {
        replay.pos = parseFloat(seek.value);
        updateReplayLabel();
        drawReplayMarker();
      }
    };
    $("speed").onchange = () => {
    };
  }
  function togglePlay() {
    if (!replay)
      return;
    replay.playing = !replay.playing;
    $("playBtn").textContent = replay.playing ? "\u23F8" : "\u25B6";
    if (replay.playing) {
      if (replay.pos >= replay.pts.length - 1)
        replay.pos = 0;
      replay.wallStart = performance.now();
      replay.traceStart = replay.pts[Math.floor(replay.pos)].t;
      const step = () => {
        if (!replay || !replay.playing)
          return;
        const speed = parseFloat($("speed").value);
        const t = replay.traceStart + (performance.now() - replay.wallStart) * speed;
        const pts = replay.pts;
        let i = 0;
        while (i < pts.length - 1 && pts[i + 1].t < t)
          i++;
        if (i >= pts.length - 1) {
          replay.pos = pts.length - 1;
          replay.playing = false;
          $("playBtn").textContent = "\u25B6";
          updateReplayLabel();
          drawReplayMarker();
          return;
        }
        const a = pts[i], b = pts[i + 1];
        const f = b.t > a.t ? Math.min(1, Math.max(0, (t - a.t) / (b.t - a.t))) : 0;
        replay.pos = i + f;
        $("seek").value = String(Math.floor(replay.pos));
        updateReplayLabel();
        drawReplayMarker();
        replay.raf = requestAnimationFrame(step);
      };
      replay.raf = requestAnimationFrame(step);
    }
  }
  function drawReplayMarker() {
    if (!replay)
      return;
    const pts = replay.pts;
    const i = Math.min(pts.length - 1, Math.floor(replay.pos));
    const j = Math.min(pts.length - 1, i + 1);
    const f = replay.pos - i;
    const lat = pts[i].lat + (pts[j].lat - pts[i].lat) * f;
    const lon = pts[i].lon + (pts[j].lon - pts[i].lon) * f;
    replay.marker.setLatLng([lat, lon]);
  }
  function updateReplayLabel() {
    if (!replay)
      return;
    const pts = replay.pts;
    const i = Math.min(pts.length - 1, Math.floor(replay.pos));
    $("replayTime").textContent = pts[i].ts ? fmtTs(pts[i].ts) : "";
  }
  function fmtTs(ts) {
    const d = new Date(ts);
    if (isNaN(d))
      return ts;
    const utc = d.toISOString().slice(0, 19).replace("T", " ") + " UTC";
    return d.toLocaleString(void 0, { hour12: false }) + "  (" + utc + ")";
  }
  function escHtml(s) {
    return s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
  }
  function toPtsLocal(features) {
    return (features || []).filter((f) => f.geometry && f.geometry.type === "Point" && Array.isArray(f.geometry.coordinates)).map((f) => ({ f, lon: f.geometry.coordinates[0], lat: f.geometry.coordinates[1], ts: f.properties?.timestamp || "", t: Date.parse(f.properties?.timestamp || "") || 0 })).sort((a, b) => a.ts.localeCompare(b.ts));
  }
  function isManual(ts) {
    if (!ts || !manualTs.size)
      return false;
    const t = Date.parse(ts);
    for (const m of manualTs) {
      if (Math.abs(t - m) <= 3e4)
        return true;
    }
    return false;
  }
  function renderGeojsonBrowsable(filtered, raw) {
    const el = $("geojsonRaw");
    const sec = $("geojsonSection");
    if (!el || !sec)
      return;
    sec.hidden = false;
    const filteredTs = new Set((filtered || []).map((f) => f.properties?.timestamp || ""));
    const cls = (ts, rejected) => rejected ? "gj-point raw-pt rejected" : isManual(ts) ? "gj-point manual" : "gj-point";
    const fBlocks = (filtered || []).map((f, i) => {
      const ts = f.properties?.timestamp || "";
      return `<span class="${cls(ts, false)}" data-idx="${i}">${escHtml(JSON.stringify(f, null, 2))}</span>`;
    });
    const rBlocks = (raw || []).map((f, i) => {
      const ts = f.properties?.timestamp || "";
      return `<span class="${cls(ts, !filteredTs.has(ts))}" data-ridx="${i}">${escHtml(JSON.stringify(f, null, 2))}</span>`;
    });
    el.innerHTML = `<span class="gj-label">// filtered trace \u2014 ${(filtered || []).length} pt(s), step with \u2190 \u2192 (click a map point to jump here)</span>
{
  "type": "FeatureCollection",
  "features": [
${fBlocks.join(",\n")}
  ]
}

<span class="gj-label">// raw measurements \u2014 ${(raw || []).length} pt(s) (includes rejected points)</span>
[
${rBlocks.join(",\n")}
]`;
  }
  function selectRaw(i) {
    const rawPts = toPtsLocal(lastRawFeatures || []);
    if (!rawPts.length || !map)
      return;
    const idx = Math.max(0, Math.min(rawPts.length - 1, i));
    const p = rawPts[idx];
    document.querySelectorAll(".gj-point.active").forEach((e) => e.classList.remove("active"));
    const el = document.querySelector(`.gj-point[data-ridx="${idx}"]`);
    if (el) {
      el.classList.add("active");
      el.scrollIntoView({ block: "center" });
    }
    if (stepMarker) {
      map.removeLayer(stepMarker);
      stepMarker = null;
    }
    const rejected = !stepPts.some((q) => q.ts === p.ts);
    stepMarker = L.circleMarker([p.lat, p.lon], { radius: 9, color: "#111", weight: 3, fillColor: rejected ? "#D55E00" : "#F0E442", fillOpacity: 0.95 }).addTo(map).bindTooltip(`${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` \xB1${Math.round(p.f.properties.accuracy_m)} m` : "") + (rejected ? " \u2014 REJECTED by the filter" : ""), { direction: "top" });
    if (stepCircle) {
      map.removeLayer(stepCircle);
      stepCircle = null;
    }
    const acc = p.f.properties?.accuracy_m;
    if (acc) {
      stepCircle = L.circle([p.lat, p.lon], { radius: acc, color: rejected ? "#D55E00" : "#F0E442", opacity: 0.5, fillOpacity: 0.08 }).addTo(map);
    }
    setStatus(`Raw point ${idx + 1}/${rawPts.length} \u2014 ${fmtTs(p.ts)}` + (rejected ? " \u2014 rejected by the filter (not in the filtered trace)" : " \u2014 kept in the filtered trace"), rejected ? "err" : "ok");
    map.setView([p.lat, p.lon], zoomForAccuracy(p.f.properties?.accuracy_m, p.lat));
  }
  function zoomForAccuracy(accM, lat) {
    if (!accM || accM <= 0)
      return 17;
    const targetMpp = 2 * accM / 480;
    const z = Math.log2(156543.03392 * Math.cos(lat * Math.PI / 180) / targetMpp);
    return Math.max(14, Math.min(19, Math.round(z)));
  }
  function stepTo(i) {
    if (!stepPts.length || !map)
      return;
    stepIdx = Math.max(0, Math.min(stepPts.length - 1, i));
    const p = stepPts[stepIdx];
    if (stepMarker) {
      map.removeLayer(stepMarker);
      stepMarker = null;
    }
    stepMarker = L.circleMarker([p.lat, p.lon], { radius: 9, color: "#111", weight: 3, fillColor: "#F0E442", fillOpacity: 0.95 }).addTo(map).bindTooltip(`${stepIdx + 1}/${stepPts.length} \u2014 ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` \xB1${Math.round(p.f.properties.accuracy_m)} m` : ""), { direction: "top" });
    if (stepCircle) {
      map.removeLayer(stepCircle);
      stepCircle = null;
    }
    const acc = p.f.properties?.accuracy_m;
    if (acc) {
      stepCircle = L.circle([p.lat, p.lon], { radius: acc, color: "#F0E442", opacity: 0.5, fillOpacity: 0.08 }).addTo(map);
    }
    document.querySelectorAll(".gj-point.active").forEach((e) => e.classList.remove("active"));
    const el = document.querySelector(`.gj-point[data-idx="${stepIdx}"]`);
    if (el) {
      el.classList.add("active");
      el.scrollIntoView({ block: "center" });
    }
    setStatus(`Point ${stepIdx + 1}/${stepPts.length} \u2014 ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? `, accuracy \xB1${Math.round(p.f.properties.accuracy_m)} m` : ""), "ok");
    map.setView([p.lat, p.lon], zoomForAccuracy(p.f.properties?.accuracy_m, p.lat));
  }
  document.addEventListener("keydown", (e) => {
    if (e.target && (e.target.tagName === "INPUT" || e.target.tagName === "TEXTAREA"))
      return;
    if (e.key === "ArrowRight") {
      stepTo(stepIdx + 1);
      e.preventDefault();
    } else if (e.key === "ArrowLeft") {
      stepTo(stepIdx - 1);
      e.preventDefault();
    }
  });
  function drawFeatures(features) {
    clearTrace();
    stepPts = toPtsLocal(features);
    renderGeojsonBrowsable(features, []);
    const pts = stepPts;
    if (!pts.length)
      return;
    startReplay(pts);
    traceLayer = L.layerGroup();
    const latlngs = pts.map((p) => [p.lat, p.lon]);
    L.polyline(latlngs, { color: "#0072B2", weight: 4, opacity: 0.8 }).addTo(traceLayer);
    for (const p of pts) {
      L.circleMarker([p.lat, p.lon], { radius: 4, color: "#005A8C", fillOpacity: 0.9 }).bindTooltip(p.ts ? fmtTs(p.ts) : "", { direction: "top", offset: [0, -6] }).addTo(traceLayer);
    }
    const last = pts[pts.length - 1];
    const acc = last.f.properties?.accuracy_m;
    const marker = L.marker([last.lat, last.lon]).addTo(traceLayer);
    marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy \xB1${Math.round(acc)} m` : ""));
    if (acc)
      L.circle([last.lat, last.lon], { radius: acc, color: "#0072B2", opacity: 0.3, fillOpacity: 0.05 }).addTo(traceLayer);
    traceLayer.addTo(map);
    if (followPosition) {
      const zoom = Math.max(map.getZoom(), 14);
      map.setView([last.lat, last.lon], zoom);
    } else {
      map.fitBounds(L.polyline(latlngs).getBounds().pad(0.2));
    }
  }
  var lastRawFeatures = [];
  function drawTraceSets(sets) {
    clearTrace();
    stepPts = toPtsLocal(sets.filtered);
    lastRawFeatures = sets.raw || [];
    renderGeojsonBrowsable(sets.filtered, sets.raw);
    renderTiming(stepPts);
    const filteredPts = stepPts;
    const rawPts = toPtsLocal(sets.raw);
    const filteredTs = new Set(filteredPts.map((p) => p.ts));
    const rawLayer = L.layerGroup();
    rawPts.forEach((p, i) => {
      L.circleMarker([p.lat, p.lon], { radius: 3, color: "#E69F00", fillOpacity: 0.7 }).bindTooltip(`raw ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` \xB1${Math.round(p.f.properties.accuracy_m)} m` : ""), { direction: "top", offset: [0, -6] }).on("click", () => selectRaw(i)).addTo(rawLayer);
    });
    const rejectedLayer = L.layerGroup();
    rawPts.forEach((p) => {
      if (!filteredTs.has(p.ts)) {
        L.circleMarker([p.lat, p.lon], { radius: 6, color: "#fff", weight: 2, fillColor: "#D55E00", fillOpacity: 0.9 }).bindTooltip(`rejected ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` \xB1${Math.round(p.f.properties.accuracy_m)} m` : ""), { direction: "top", offset: [0, -6] }).addTo(rejectedLayer);
      }
    });
    const filteredLayer = L.layerGroup();
    if (filteredPts.length) {
      const latlngs = filteredPts.map((p) => [p.lat, p.lon]);
      L.polyline(latlngs, { color: "#0072B2", weight: 4, opacity: 0.8 }).addTo(filteredLayer);
      filteredPts.forEach((p, i) => {
        L.circleMarker([p.lat, p.lon], { radius: 4, color: "#005A8C", fillOpacity: 0.9 }).bindTooltip(p.ts ? fmtTs(p.ts) : "", { direction: "top", offset: [0, -6] }).on("click", () => stepTo(i)).addTo(filteredLayer);
      });
      const last = filteredPts[filteredPts.length - 1];
      const acc = last.f.properties?.accuracy_m;
      const marker = L.marker([last.lat, last.lon]).addTo(filteredLayer);
      marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy \xB1${Math.round(acc)} m` : ""));
      if (acc)
        L.circle([last.lat, last.lon], { radius: acc, color: "#0072B2", opacity: 0.3, fillOpacity: 0.05 }).addTo(filteredLayer);
      if (followPosition) {
        const zoom = Math.max(map.getZoom(), 14);
        map.setView([last.lat, last.lon], zoom);
      } else {
        const all = [...latlngs, ...rawPts.map((p) => [p.lat, p.lon])];
        map.fitBounds(L.polyline(all).getBounds().pad(0.2));
      }
    }
    window._traceLayerControl = L.control.layers(null, {
      "Trace (filtered)": filteredLayer,
      "Raw measurements": rawLayer,
      "Rejected (filtered out)": rejectedLayer
    }, { collapsed: false }).addTo(map);
    filteredLayer.addTo(map);
    rawLayer.addTo(map);
    rejectedLayer.addTo(map);
    traceLayer = filteredLayer;
    rawLayerRef = rawLayer;
    window._rejectedLayer = rejectedLayer;
    if (filteredPts.length)
      stepTo(filteredPts.length - 1);
  }
  async function unlock() {
    const pass = $("passphrase").value;
    if (!pass)
      return;
    $("unlockBtn").disabled = true;
    try {
      const sealed = findFile(scanData.tree, "keystore.sealed");
      if (!sealed)
        throw new Error("keystore.sealed not found in " + scanData.root + " \u2014 export it from the Android app (Settings)");
      const bytes = await fetchFile(sealed.path);
      sealedSets = traceSets(await unsealKeystore(bytes, pass));
      passphrase = pass;
      sealedMtime = sealed.mtime;
      setStatus(`Unlocked \u2714 \u2014 trace ${sealedSets.filtered.length} pt(s), raw ${sealedSets.raw.length} pt(s) (${sealed.path})`, "ok");
      drawTraceSets(sealedSets);
    } catch (e) {
      setStatus("Unlock failed: " + e.message, "err");
    } finally {
      $("unlockBtn").disabled = false;
    }
  }
  function findFile(node, name) {
    if (node.type === "file" && node.name === name)
      return node;
    for (const c of node.children || []) {
      const r = findFile(c, name);
      if (r)
        return r;
    }
    return null;
  }
  async function importGeojson(file) {
    const text = await file.text();
    const j = JSON.parse(text);
    const features = j.type === "FeatureCollection" ? j.features : j.type === "Feature" ? [j] : [];
    drawFeatures(features);
    setStatus(`${features.length} point(s) imported from ${file.name}`, "ok");
  }
  async function importBackup(file) {
    const text = await file.text();
    let j;
    try {
      j = JSON.parse(text);
    } catch (e) {
      setStatus("Backup import failed: not valid JSON (" + e.message + ")", "err");
      return;
    }
    if (!j || j.app?.name !== "FindMe" || !j.exportedAt) {
      setStatus("Backup import failed: not a FindMe backup (missing app.name/exportedAt)", "err");
      return;
    }
    const events = j.events || [];
    manualTs = new Set(events.filter((e) => (e.type || e.event) === "manual_refresh").map((e) => Date.parse(e.ts || e.timestamp || "")).filter((t) => !isNaN(t)));
    backups[file.name] = j;
    refreshBackupSelectors();
    renderAnalysis(file.name);
    if (Object.keys(backups).length >= 2)
      renderCompare();
    const filtered = j.traceFiltered || [];
    const raw = j.traceRaw || [];
    if (filtered.length || raw.length) {
      drawTraceSets({ filtered, raw });
      setStatus(`Backup imported: ${file.name} \u2014 trace displayed (${filtered.length} filtered / ${raw.length} raw pts), ${events.length} events`, "ok");
    } else {
      setStatus(`Backup imported: ${file.name} (${j.app.version}, ${events.length} events) \u2014 no trace in this export`, "ok");
    }
  }
  function setupTabs() {
    const ti = $("tabImport");
    const tm = $("tabMurena");
    const vi = $("viewImport");
    const vm = $("viewMurena");
    if (!ti || !tm || !vi || !vm)
      return;
    ti.onclick = () => {
      ti.classList.add("on");
      tm.classList.remove("on");
      vi.hidden = false;
      vm.hidden = true;
    };
    tm.onclick = () => {
      tm.classList.add("on");
      ti.classList.remove("on");
      vm.hidden = false;
      vi.hidden = true;
    };
  }
  function renderTiming(pts) {
    const sec = $("timingSection"), pre = $("timingReport");
    if (!sec || !pre)
      return;
    if (!pts || pts.length < 2) {
      sec.hidden = true;
      return;
    }
    sec.hidden = false;
    const dts = [];
    for (let i = 1; i < pts.length; i++) {
      const dt = (pts[i].t - pts[i - 1].t) / 1e3;
      if (dt > 0)
        dts.push(dt);
    }
    dts.sort((a, b) => a - b);
    const q = (p) => dts.length ? dts[Math.min(dts.length - 1, Math.floor(dts.length * p))] : 0;
    const mean = dts.length ? dts.reduce((a, b) => a + b, 0) / dts.length : 0;
    const gaps = [];
    for (let i = 1; i < pts.length; i++) {
      const dt = (pts[i].t - pts[i - 1].t) / 1e3;
      if (dt > 300)
        gaps.push({ from: pts[i - 1].ts, to: pts[i].ts, dt });
    }
    gaps.sort((a, b) => b.dt - a.dt);
    const fmt = (s) => s >= 60 ? `${Math.floor(s / 60)} min ${Math.round(s % 60)} s` : `${Math.round(s)} s`;
    pre.textContent = `Timing \u2014 ${pts.length} filtered points, ${dts.length} intervals
\u0394t: min ${fmt(q(0))} \xB7 p50 ${fmt(q(0.5))} \xB7 p90 ${fmt(q(0.9))} \xB7 max ${fmt(q(1))} \xB7 mean ${fmt(mean)}
(gaps > 5 min mean the device did not record/wake during that period)
gaps > 5 min: ${gaps.length}${gaps.length ? "\n" + gaps.slice(0, 10).map((g) => `  ${fmt(g.dt)}  ${g.from} \u2192 ${g.to}`).join("\n") : ""}`;
  }
  var backups = {};
  function analyzeBackup(j) {
    const log = j.diagnosticLog || "";
    const lines = log.split("\n");
    const fix = { count: 0, sumMs: 0, maxMs: 0, sumAcc: 0, accCount: 0, byProvider: {} };
    const reused = { count: 0, sumAge: 0, maxAge: 0 };
    let offline = 0, daemon = 0, errors = 0;
    for (const ln of lines) {
      let m = ln.match(/fresh (?:fused )?fix in (\d+) ms, provider=(\w+), accuracy=(-?[\d.]+) m/);
      if (m) {
        const ms = +m[1], prov = m[2], acc = +m[3];
        fix.count++;
        fix.sumMs += ms;
        fix.maxMs = Math.max(fix.maxMs, ms);
        if (acc >= 0) {
          fix.sumAcc += acc;
          fix.accCount++;
        }
        fix.byProvider[prov] = (fix.byProvider[prov] || 0) + 1;
        continue;
      }
      m = ln.match(/reused (?:fused )?last known \(age (\d+) s\)|fallback to last known \(age (\d+) s\)/);
      if (m) {
        const age = +(m[1] || m[2]);
        reused.count++;
        reused.sumAge += age;
        reused.maxAge = Math.max(reused.maxAge, age);
        continue;
      }
      if (/cycle error \(position queued\)/.test(ln))
        offline++;
      if (/daemon: position published/.test(ln))
        daemon++;
      if (/error|erreur/i.test(ln))
        errors++;
    }
    const events = j.events || [];
    const evByType = {};
    for (const e of events) {
      const t = e.type || e.event || "unknown";
      evByType[t] = (evByType[t] || 0) + 1;
    }
    const sensorNames = (j.sensors?.names || []).map((s) => String(s).toLowerCase());
    const hasAccel = sensorNames.some((s) => s.includes("accelerometer") || s.includes("acceleration"));
    const providers = j.locationProviders || [];
    const gpsOn = providers.some((p) => /gps/.test(p.name) && p.enabled);
    const netOn = providers.some((p) => /network/.test(p.name) && p.enabled);
    return {
      app: j.app,
      exportedAt: j.exportedAt,
      device: j.device || {},
      settings: j.settings || {},
      fix,
      reused,
      offline,
      daemon,
      errors,
      evByType,
      eventCount: events.length,
      sensorCount: j.sensors?.count ?? 0,
      hasAccel,
      gpsOn,
      netOn
    };
  }
  function fmtMs(x) {
    return x >= 1e3 ? (x / 1e3).toFixed(1) + " s" : Math.round(x) + " ms";
  }
  function showView(v) {
    const mapWrap = $("mapWrap"), rv = $("reportView"), cv = $("compareView");
    const bMap = $("viewMap"), bAna = $("viewAnalysis"), bCmp = $("viewCompare");
    if (!mapWrap || !rv || !cv)
      return;
    mapWrap.hidden = v !== "map";
    rv.hidden = v !== "analysis";
    cv.hidden = v !== "compare";
    bMap && bMap.classList.toggle("on", v === "map");
    bAna && bAna.classList.toggle("on", v === "analysis");
    bCmp && bCmp.classList.toggle("on", v === "compare");
    if (v === "map" && map)
      setTimeout(() => map.invalidateSize(), 50);
  }
  function setupViewTabs() {
    $("viewMap") && ($("viewMap").onclick = () => showView("map"));
    $("viewAnalysis") && ($("viewAnalysis").onclick = () => showView("analysis"));
    $("viewCompare") && ($("viewCompare").onclick = () => showView("compare"));
  }
  var kv = (k, v) => `<div><b>${escHtml(k)}</b></div><div>${escHtml(String(v))}</div>`;
  function renderAnalysis(name) {
    const j = backups[name];
    const rv = $("reportView");
    if (!j || !rv)
      return;
    const a = analyzeBackup(j);
    const avgFix = a.fix.count ? a.fix.sumMs / a.fix.count : 0;
    const avgAcc = a.fix.accCount ? a.fix.sumAcc / a.fix.accCount : 0;
    const avgReuse = a.reused.count ? a.reused.sumAge / a.reused.count : 0;
    const reusePct = a.fix.count + a.reused.count ? Math.round(100 * a.reused.count / (a.fix.count + a.reused.count)) : 0;
    const implications = [];
    if (avgFix > 5e3)
      implications.push(`Slow fixes (avg ${fmtMs(avgFix)}): the map updates late after each refresh.`);
    if (reusePct > 30)
      implications.push(`${reusePct}% of positions are reused last-known (avg age ${Math.round(avgReuse)} s): markers can lag behind the real position.`);
    if (avgAcc > 100)
      implications.push(`Low accuracy (avg \xB1${Math.round(avgAcc)} m): wide uncertainty circles, noisy trace.`);
    if (!a.gpsOn && a.netOn)
      implications.push("GPS off: network-only fixes \u2192 accuracy of several km at cold start.");
    if (!a.hasAccel)
      implications.push("No accelerometer: movement detection falls back to GPS speed only \u2192 coarser adaptive intervals.");
    if (a.offline > 0)
      implications.push(`${a.offline} offline cycle(s): positions were queued locally and sent later (possible gaps).`);
    if (a.daemon > 0)
      implications.push(`${a.daemon} daemon publish(es): recording worked with the app closed.`);
    if (a.errors > 0)
      implications.push(`${a.errors} error line(s) in the log.`);
    if (a.settings.recordingActive === false)
      implications.push("Recording was OFF at export time.");
    const provStr = Object.entries(a.fix.byProvider).map(([p, c]) => `${p}: ${c}`).join(", ") || "none";
    rv.innerHTML = `
    <h2>\u{1F4CB} Backup analysis \u2014 ${escHtml(name)}</h2>
    <div class="card"><h3>Device &amp; app</h3><div class="kv">
      ${kv("App", `${a.app?.name || "FindMe"} ${a.app?.version || "?"} (build ${a.app?.versionCode ?? "?"})`)}
      ${kv("Exported at", a.exportedAt)}
      ${kv("Phone", `${a.device.manufacturer || "?"} ${a.device.model || "?"} \u2014 Android ${a.device.android || "?"} (API ${a.device.sdkInt ?? "?"})`)}
      ${kv("Performance", `${a.device.totalRamMb ?? "?"} MB RAM \xB7 ${a.device.cores ?? "?"} cores \xB7 ${a.sensorCount} sensors \xB7 accelerometer ${a.hasAccel ? "yes" : "NO"}`)}
      ${kv("Location providers", `GPS ${a.gpsOn ? "on" : "OFF"} \xB7 network ${a.netOn ? "on" : "OFF"}`)}
    </div></div>
    <div class="card"><h3>Measured positions (from the diagnostic log)</h3><div class="kv">
      ${kv("Fresh fixes", `${a.fix.count} \u2014 avg latency ${fmtMs(avgFix)} (max ${fmtMs(a.fix.maxMs)}), avg accuracy \xB1${Math.round(avgAcc)} m`)}
      ${kv("Fix providers", provStr)}
      ${kv("Reused last-known", `${a.reused.count} (avg age ${Math.round(avgReuse)} s, max ${a.reused.maxAge} s)`)}
      ${kv("Offline cycles / daemon / errors", `${a.offline} / ${a.daemon} / ${a.errors}`)}
      ${kv("Events", `${a.eventCount} (${Object.entries(a.evByType).map(([t, c]) => `${t}\xD7${c}`).join(", ") || "none"})`)}
    </div></div>
    <div class="card"><h3>App settings at export</h3><div class="kv">
      ${kv("Retention", `${a.settings.retentionDays} days`)}
      ${kv("Refresh intervals", `vehicle ${a.settings.intervalVehicle} \xB7 walking ${a.settings.intervalWalking} \xB7 stopped ${a.settings.intervalStopped}`)}
      ${kv("Recording active", a.settings.recordingActive)}
    </div></div>
    <div class="card implications"><h3>\u2192 What this means for FindMe results</h3><ul>
      ${implications.length ? implications.map((s) => `<li>${escHtml(s)}</li>`).join("") : "<li>Nothing abnormal detected.</li>"}
    </ul></div>`;
    showView("analysis");
  }
  function refreshBackupSelectors() {
    const names = Object.keys(backups);
    for (const id of ["backupSelect", "refSelect"]) {
      const sel = $(id);
      if (!sel)
        continue;
      sel.innerHTML = names.map((n) => `<option>${escHtml(n)}</option>`).join("");
    }
    if (names.length >= 2 && $("refSelect"))
      $("refSelect").value = names[0];
    if (names.length && $("backupSelect"))
      $("backupSelect").value = names[names.length - 1];
  }
  function renderCompare() {
    const refName = $("refSelect")?.value;
    const cmpName = $("backupSelect")?.value;
    const host = $("compareTable");
    if (!host || !refName || !cmpName || !backups[refName] || !backups[cmpName])
      return;
    const r = analyzeBackup(backups[refName]);
    const c = analyzeBackup(backups[cmpName]);
    const avgFix = (a) => a.fix.count ? a.fix.sumMs / a.fix.count : 0;
    const avgAcc = (a) => a.fix.accCount ? Math.round(a.fix.sumAcc / a.fix.accCount) : 0;
    const row = (label, rv, cv) => {
      const diff = String(rv) !== String(cv);
      return `<tr><td>${escHtml(label)}</td><td class="${diff ? "diff" : ""}">${escHtml(String(rv))}</td><td class="${diff ? "diff" : ""}">${escHtml(String(cv))}</td></tr>`;
    };
    host.innerHTML = `
    <h2>\u2696\uFE0F Compare: ${escHtml(refName)} (reference) vs ${escHtml(cmpName)}</h2>
    <p class="hint">Cells highlighted in yellow differ between the two phones \u2014 these are the likely causes of different FindMe behavior.</p>
    <table class="cmp">
      <tr><th>Metric</th><th>Reference (${escHtml(refName)})</th><th>Compared (${escHtml(cmpName)})</th></tr>
      ${row("App version", r.app?.version, c.app?.version)}
      ${row("Device", `${r.device.manufacturer} ${r.device.model}`, `${c.device.manufacturer} ${c.device.model}`)}
      ${row("Android / API", `${r.device.android}/${r.device.sdkInt}`, `${c.device.android}/${c.device.sdkInt}`)}
      ${row("RAM (MB)", r.device.totalRamMb, c.device.totalRamMb)}
      ${row("CPU cores", r.device.cores, c.device.cores)}
      ${row("Sensors", r.sensorCount, c.sensorCount)}
      ${row("Accelerometer", r.hasAccel, c.hasAccel)}
      ${row("GPS provider on", r.gpsOn, c.gpsOn)}
      ${row("Fresh fixes", r.fix.count, c.fix.count)}
      ${row("Avg fix latency", fmtMs(avgFix(r)), fmtMs(avgFix(c)))}
      ${row("Avg accuracy (m)", avgAcc(r), avgAcc(c))}
      ${row("Reused last-known", r.reused.count, c.reused.count)}
      ${row("Offline cycles", r.offline, c.offline)}
      ${row("Daemon publishes", r.daemon, c.daemon)}
      ${row("Log errors", r.errors, c.errors)}
      ${row("Events", r.eventCount, c.eventCount)}
      ${row("Retention (days)", r.settings.retentionDays, c.settings.retentionDays)}
      ${row("Intervals vehicle/walk/stop", `${r.settings.intervalVehicle}/${r.settings.intervalWalking}/${r.settings.intervalStopped}`, `${c.settings.intervalVehicle}/${c.settings.intervalWalking}/${c.settings.intervalStopped}`)}
    </table>`;
  }
  function setStatus(msg, cls) {
    const s = $("unlockStatus");
    s.textContent = msg;
    s.className = "status " + (cls || "");
  }
  $("unlockBtn").onclick = unlock;
  $("refreshBtn").onclick = refreshScan;
  $("geojsonFile").onchange = (e) => e.target.files[0] && importGeojson(e.target.files[0]);
  $("backupFile").onchange = (e) => e.target.files[0] && importBackup(e.target.files[0]);
  setupTabs();
  setupViewTabs();
  $("backupSelect").onchange = () => {
    renderAnalysis($("backupSelect").value);
    renderCompare();
  };
  $("refSelect").onchange = () => renderCompare();
  $("followBtn").onclick = () => {
    followPosition = true;
    updateFollowBtn();
    if (sealedSets)
      drawTraceSets(sealedSets);
  };
  refreshScan();
  setInterval(refreshScan, 3e4);
})();
