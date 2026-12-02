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
    if (stepMarker) {
      map.removeLayer(stepMarker);
      stepMarker = null;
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
  function renderGeojsonBrowsable(filtered, raw) {
    const el = $("geojsonRaw");
    const sec = $("geojsonSection");
    if (!el || !sec)
      return;
    sec.hidden = false;
    const blocks = (filtered || []).map((f, i) => `<span class="gj-point" data-idx="${i}">${escHtml(JSON.stringify(f, null, 2))}</span>`);
    el.innerHTML = `<span class="gj-label">// filtered trace \u2014 ${(filtered || []).length} pt(s), step with \u2190 \u2192</span>
{
  "type": "FeatureCollection",
  "features": [
${blocks.join(",\n")}
  ]
}

<span class="gj-label">// raw measurements \u2014 ${(raw || []).length} pt(s)</span>
` + escHtml(JSON.stringify(raw || [], null, 2));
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
    stepMarker = L.circleMarker([p.lat, p.lon], { radius: 9, color: "#f59e0b", weight: 3, fillColor: "#f59e0b", fillOpacity: 0.9 }).addTo(map).bindTooltip(`${stepIdx + 1}/${stepPts.length} \u2014 ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` \xB1${Math.round(p.f.properties.accuracy_m)} m` : ""), { direction: "top" });
    document.querySelectorAll(".gj-point.active").forEach((e) => e.classList.remove("active"));
    const el = document.querySelector(`.gj-point[data-idx="${stepIdx}"]`);
    if (el) {
      el.classList.add("active");
      el.scrollIntoView({ block: "center" });
    }
    setStatus(`Point ${stepIdx + 1}/${stepPts.length} \u2014 ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? `, accuracy \xB1${Math.round(p.f.properties.accuracy_m)} m` : ""), "ok");
    map.setView([p.lat, p.lon], Math.max(map.getZoom(), 15));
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
    L.polyline(latlngs, { color: "#3b82f6", weight: 4, opacity: 0.8 }).addTo(traceLayer);
    for (const p of pts) {
      L.circleMarker([p.lat, p.lon], { radius: 4, color: "#1d4ed8", fillOpacity: 0.9 }).bindTooltip(p.ts ? fmtTs(p.ts) : "", { direction: "top", offset: [0, -6] }).addTo(traceLayer);
    }
    const last = pts[pts.length - 1];
    const acc = last.f.properties?.accuracy_m;
    const marker = L.marker([last.lat, last.lon]).addTo(traceLayer);
    marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy \xB1${Math.round(acc)} m` : ""));
    if (acc)
      L.circle([last.lat, last.lon], { radius: acc, color: "#3b82f6", opacity: 0.3, fillOpacity: 0.05 }).addTo(traceLayer);
    traceLayer.addTo(map);
    if (followPosition) {
      const zoom = Math.max(map.getZoom(), 14);
      map.setView([last.lat, last.lon], zoom);
    } else {
      map.fitBounds(L.polyline(latlngs).getBounds().pad(0.2));
    }
  }
  function drawTraceSets(sets) {
    clearTrace();
    stepPts = toPtsLocal(sets.filtered);
    renderGeojsonBrowsable(sets.filtered, sets.raw);
    const filteredPts = stepPts;
    const rawPts = toPtsLocal(sets.raw);
    const rawLayer = L.layerGroup();
    for (const p of rawPts) {
      L.circleMarker([p.lat, p.lon], { radius: 3, color: "#d97706", fillOpacity: 0.7 }).bindTooltip(`raw ${fmtTs(p.ts)}` + (p.f.properties?.accuracy_m ? ` \xB1${Math.round(p.f.properties.accuracy_m)} m` : ""), { direction: "top", offset: [0, -6] }).addTo(rawLayer);
    }
    const filteredLayer = L.layerGroup();
    if (filteredPts.length) {
      const latlngs = filteredPts.map((p) => [p.lat, p.lon]);
      L.polyline(latlngs, { color: "#3b82f6", weight: 4, opacity: 0.8 }).addTo(filteredLayer);
      for (const p of filteredPts) {
        L.circleMarker([p.lat, p.lon], { radius: 4, color: "#1d4ed8", fillOpacity: 0.9 }).bindTooltip(p.ts ? fmtTs(p.ts) : "", { direction: "top", offset: [0, -6] }).addTo(filteredLayer);
      }
      const last = filteredPts[filteredPts.length - 1];
      const acc = last.f.properties?.accuracy_m;
      const marker = L.marker([last.lat, last.lon]).addTo(filteredLayer);
      marker.bindPopup(`<b>Current position</b><br>${fmtTs(last.ts)}` + (acc ? `<br>accuracy \xB1${Math.round(acc)} m` : ""));
      if (acc)
        L.circle([last.lat, last.lon], { radius: acc, color: "#3b82f6", opacity: 0.3, fillOpacity: 0.05 }).addTo(filteredLayer);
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
      "Raw measurements": rawLayer
    }, { collapsed: false }).addTo(map);
    filteredLayer.addTo(map);
    rawLayer.addTo(map);
    traceLayer = filteredLayer;
    rawLayerRef = rawLayer;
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
  function setStatus(msg, cls) {
    const s = $("unlockStatus");
    s.textContent = msg;
    s.className = "status " + (cls || "");
  }
  $("unlockBtn").onclick = unlock;
  $("refreshBtn").onclick = refreshScan;
  $("geojsonFile").onchange = (e) => e.target.files[0] && importGeojson(e.target.files[0]);
  $("followBtn").onclick = () => {
    followPosition = true;
    updateFollowBtn();
    if (sealedSets)
      drawTraceSets(sealedSets);
  };
  refreshScan();
  setInterval(refreshScan, 3e4);
})();
