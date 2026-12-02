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
    const d = j.device || {};
    const s = j.settings || {};
    const providers = (j.locationProviders || []).map((p) => `${p.name}${p.enabled ? " (on)" : " (off)"}`).join(", ");
    const events = j.events || [];
    const evLines = events.slice(-50).map((e) => `  ${e.timestamp || e.ts || "?"} \u2014 ${e.type || e.event || JSON.stringify(e)}`);
    const log = j.diagnosticLog || "";
    const logTail = log ? log.split("\n").slice(-30).join("\n") : "(empty)";
    const report = `FindMe backup \u2014 ${file.name}
app: ${j.app.name} ${j.app.version} (code ${j.app.versionCode}) \u2014 exported ${j.exportedAt}
device: ${d.manufacturer || "?"} ${d.model || "?"} (${d.device || "?"}, Android ${d.android || "?"} API ${d.sdkInt || "?"})
  cores: ${d.cores ?? "?"} \xB7 RAM: ${d.totalRamMb ?? "?"} MB \xB7 abi: ${d.abi || "?"}
sensors: ${j.sensors?.count ?? 0} (${(j.sensors?.names || []).slice(0, 8).join(", ")}${(j.sensors?.names || []).length > 8 ? ", \u2026" : ""})
location providers: ${providers || "(none)"}
settings: retention=${s.retentionDays} j \xB7 vehicle=${s.intervalVehicle} \xB7 walking=${s.intervalWalking} \xB7 stopped=${s.intervalStopped}
  recordingActive=${s.recordingActive} \xB7 hasMurenaAccount=${s.hasMurenaAccount} \xB7 hasGroup=${s.hasGroup}
events: ${events.length} total (last 50 shown)
${evLines.join("\n") || "  (none)"}
diagnostic log (last 30 lines, ${log.length} chars total):
${logTail}`;
    const sec = $("backupSection");
    const pre = $("backupReport");
    if (sec && pre) {
      sec.hidden = false;
      pre.textContent = report;
      sec.open = true;
    }
    backups[file.name] = j;
    refreshBackupSelectors();
    renderAnalysis(file.name);
    if (Object.keys(backups).length >= 2)
      renderCompare();
    setStatus(`Backup imported: ${file.name} (${j.app.version}, ${events.length} events)`, "ok");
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
    const hasAccel = sensorNames.some((s) => s.includes("accelerometer"));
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
  function renderAnalysis(name) {
    const j = backups[name];
    if (!j)
      return;
    const a = analyzeBackup(j);
    const sec = $("analysisSection"), pre = $("analysisReport");
    if (!sec || !pre)
      return;
    sec.hidden = false;
    sec.open = true;
    const avgFix = a.fix.count ? a.fix.sumMs / a.fix.count : 0;
    const avgAcc = a.fix.accCount ? a.fix.sumAcc / a.fix.accCount : 0;
    const avgReuse = a.reused.count ? a.reused.sumAge / a.reused.count : 0;
    const reusePct = a.fix.count + a.reused.count ? Math.round(100 * a.reused.count / (a.fix.count + a.reused.count)) : 0;
    const implications = [];
    if (avgFix > 5e3)
      implications.push(`slow fixes (avg ${fmtMs(avgFix)}): the map updates late after each refresh`);
    if (reusePct > 30)
      implications.push(`${reusePct}% of positions are reused last-known (avg age ${Math.round(avgReuse)} s): markers can lag behind the real position`);
    if (avgAcc > 100)
      implications.push(`low accuracy (avg \xB1${Math.round(avgAcc)} m): wide uncertainty circles, noisy trace`);
    if (!a.gpsOn && a.netOn)
      implications.push("GPS off: network-only fixes \u2192 few km accuracy at cold start");
    if (!a.hasAccel)
      implications.push("no accelerometer: movement detection falls back to GPS speed only \u2192 coarser adaptive intervals");
    if (a.offline > 0)
      implications.push(`${a.offline} offline cycle(s): positions were queued locally and sent later (gaps if the queue was lost)`);
    if (a.daemon > 0)
      implications.push(`${a.daemon} daemon publish(es): recording worked with the app closed`);
    if (a.errors > 0)
      implications.push(`${a.errors} error line(s) in the log`);
    if (a.settings.recordingActive === false)
      implications.push("recording was OFF at export time");
    const provStr = Object.entries(a.fix.byProvider).map(([p, c]) => `${p}:${c}`).join(" ") || "(none)";
    pre.textContent = `Analysis \u2014 ${name} (${a.app?.version || "?"} @ ${a.exportedAt})
device: ${a.device.model || "?"} (Android ${a.device.android || "?"}, ${a.device.totalRamMb ?? "?"} MB RAM, ${a.device.cores ?? "?"} cores, ${a.sensorCount} sensors, accelerometer=${a.hasAccel ? "yes" : "NO"})
providers: GPS=${a.gpsOn ? "on" : "OFF"} \xB7 network=${a.netOn ? "on" : "OFF"}
fixes: ${a.fix.count} fresh (avg ${fmtMs(avgFix)}, max ${fmtMs(a.fix.maxMs)}, avg \xB1${Math.round(avgAcc)} m) [${provStr}] \xB7 ${a.reused.count} reused (avg age ${Math.round(avgReuse)} s, max ${a.reused.maxAge} s)
offline cycles: ${a.offline} \xB7 daemon publishes: ${a.daemon} \xB7 log errors: ${a.errors}
events: ${a.eventCount} (${Object.entries(a.evByType).map(([t, c]) => `${t}:${c}`).join(" ") || "none"})
settings: retention=${a.settings.retentionDays} j \xB7 intervals vehicle=${a.settings.intervalVehicle} / walking=${a.settings.intervalWalking} / stopped=${a.settings.intervalStopped} \xB7 recordingActive=${a.settings.recordingActive}

\u2192 Implications for FindMe results:
${implications.length ? implications.map((s) => "  \u2022 " + s).join("\n") : "  \u2022 nothing abnormal detected"}`;
  }
  function refreshBackupSelectors() {
    const names = Object.keys(backups);
    for (const id of ["backupSelect", "refSelect"]) {
      const sel = $(id);
      if (!sel)
        continue;
      sel.innerHTML = names.map((n) => `<option>${escHtml(n)}</option>`).join("");
    }
    const cmp = $("compareSection");
    if (cmp)
      cmp.hidden = names.length < 2;
    if (names.length >= 2 && $("refSelect"))
      $("refSelect").value = names[0];
    if (names.length && $("backupSelect"))
      $("backupSelect").value = names[names.length - 1];
  }
  function renderCompare() {
    const refName = $("refSelect")?.value;
    const cmpName = $("backupSelect")?.value;
    const pre = $("compareReport");
    if (!pre || !refName || !cmpName || !backups[refName] || !backups[cmpName])
      return;
    const r = analyzeBackup(backups[refName]);
    const c = analyzeBackup(backups[cmpName]);
    const row = (label, rv, cv) => {
      const diff = rv !== cv ? "  \u2190 differs" : "";
      return `${label.padEnd(28)} ${String(rv).padEnd(24)} ${String(cv)}${diff}`;
    };
    const avgFix = (a) => a.fix.count ? Math.round(a.fix.sumMs / a.fix.count) : 0;
    const avgAcc = (a) => a.fix.accCount ? Math.round(a.fix.sumAcc / a.fix.accCount) : 0;
    pre.textContent = `Comparison \u2014 reference vs compared
${"metric".padEnd(28)} ${"REFERENCE".padEnd(24)} COMPARED
${row("backup file", refName, cmpName)}
${row("app version", r.app?.version, c.app?.version)}
${row("device", `${r.device.manufacturer} ${r.device.model}`, `${c.device.manufacturer} ${c.device.model}`)}
${row("Android / API", `${r.device.android}/${r.device.sdkInt}`, `${c.device.android}/${c.device.sdkInt}`)}
${row("RAM (MB)", r.device.totalRamMb, c.device.totalRamMb)}
${row("sensors", r.sensorCount, c.sensorCount)}
${row("accelerometer", r.hasAccel, c.hasAccel)}
${row("GPS on", r.gpsOn, c.gpsOn)}
${row("fresh fixes", r.fix.count, c.fix.count)}
${row("avg fix latency", fmtMs(avgFix(r)), fmtMs(avgFix(c)))}
${row("avg accuracy (m)", avgAcc(r), avgAcc(c))}
${row("reused last-known", r.reused.count, c.reused.count)}
${row("offline cycles", r.offline, c.offline)}
${row("daemon publishes", r.daemon, c.daemon)}
${row("log errors", r.errors, c.errors)}
${row("events", r.eventCount, c.eventCount)}
${row("retention (d)", r.settings.retentionDays, c.settings.retentionDays)}
${row("intervals v/w/s", `${r.settings.intervalVehicle}/${r.settings.intervalWalking}/${r.settings.intervalStopped}`, `${c.settings.intervalVehicle}/${c.settings.intervalWalking}/${c.settings.intervalStopped}`)}`;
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
