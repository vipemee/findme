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
      throw new Error("Format de cl\xE9 scell\xE9e inconnu (magic)");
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
    const plain = await crypto.subtle.decrypt({ name: "AES-GCM", iv }, key, ciphertext);
    const text = new TextDecoder().decode(plain);
    try {
      return JSON.parse(text);
    } catch (e) {
      throw new Error("Contenu non JSON \u2014 ancien format (\xE9tat MLS brut). R\xE9exportez la cl\xE9 scell\xE9e depuis la version \xE0 jour de l'app Android (Param\xE8tres).");
    }
  }
  function traceFeatures(envelope) {
    if (!envelope || envelope.kind !== "findme-trace" || !Array.isArray(envelope.features)) {
      throw new Error("Enveloppe inconnue (kind=" + (envelope && envelope.kind) + ")");
    }
    return envelope.features;
  }

  // src/main.js
  var $ = (id) => document.getElementById(id);
  var map = L.map("map").setView([48.8566, 2.3522], 5);
  L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
    maxZoom: 19,
    attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>'
  }).addTo(map);
  var traceLayer = null;
  var sealedTrace = null;
  var passphrase = null;
  var sealedMtime = null;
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
          sealedTrace = traceFeatures(await unsealKeystore(await fetchFile(sealed.path), passphrase));
          sealedMtime = sealed.mtime;
          drawFeatures(sealedTrace);
          setStatus(`D\xE9verrouill\xE9 \u2714 \u2014 ${sealedTrace.length} point(s) (trace mise \xE0 jour ${fmtTs(sealedMtime)})`, "ok");
        } catch (e) {
          setStatus("\xC9chec du d\xE9verrouillage : " + e.message, "err");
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
        label.title = "Cliquer pour afficher ce dossier sur la carte";
        label.onclick = () => selectStore(node.path);
      }
    } else {
      li.className = "file";
      label.textContent = "\u{1F4C4} " + node.name;
      const meta = document.createElement("span");
      meta.className = "meta";
      meta.textContent = ` ${(node.size / 1024).toFixed(1)} Ko \xB7 ${fmtTs(node.mtime)}`;
      label.appendChild(meta);
      if (node.name === "keystore.sealed")
        label.insertAdjacentHTML("beforeend", '<span class="badge sealed">scell\xE9e</span>');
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
    if (!sealedTrace) {
      setStatus("Dossier " + storePath + " : blobs chiffr\xE9s MLS \u2014 d\xE9verrouillez avec votre phrase de passe pour lire la trace.", "err");
      return;
    }
    drawFeatures(sealedTrace);
    setStatus(`${sealedTrace.length} point(s) de la trace scell\xE9e \u2014 dossier ${storePath}`, "ok");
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
  function clearTrace() {
    if (traceLayer) {
      map.removeLayer(traceLayer);
      traceLayer = null;
    }
  }
  function fmtTs(ts) {
    const d = new Date(ts);
    if (isNaN(d))
      return ts;
    const utc = d.toISOString().slice(0, 19).replace("T", " ") + " UTC";
    return d.toLocaleString(void 0, { hour12: false }) + "  (" + utc + ")";
  }
  function drawFeatures(features) {
    clearTrace();
    const pts = features.filter((f) => f.geometry && f.geometry.type === "Point" && Array.isArray(f.geometry.coordinates)).map((f) => ({ f, lon: f.geometry.coordinates[0], lat: f.geometry.coordinates[1], ts: f.properties?.timestamp || "" })).sort((a, b) => a.ts.localeCompare(b.ts));
    if (!pts.length)
      return;
    traceLayer = L.layerGroup();
    const latlngs = pts.map((p) => [p.lat, p.lon]);
    L.polyline(latlngs, { color: "#3b82f6", weight: 4, opacity: 0.8 }).addTo(traceLayer);
    for (const p of pts) {
      L.circleMarker([p.lat, p.lon], { radius: 4, color: "#1d4ed8", fillOpacity: 0.9 }).bindTooltip(p.ts ? fmtTs(p.ts) : "", { direction: "top", offset: [0, -6] }).addTo(traceLayer);
    }
    const last = pts[pts.length - 1];
    const acc = last.f.properties?.accuracy_m;
    const marker = L.marker([last.lat, last.lon]).addTo(traceLayer);
    marker.bindPopup(`<b>Position courante</b><br>${fmtTs(last.ts)}` + (acc ? `<br>pr\xE9cision \xB1${Math.round(acc)} m` : ""));
    if (acc)
      L.circle([last.lat, last.lon], { radius: acc, color: "#3b82f6", opacity: 0.3, fillOpacity: 0.05 }).addTo(traceLayer);
    traceLayer.addTo(map);
    map.fitBounds(L.polyline(latlngs).getBounds().pad(0.2));
  }
  async function unlock() {
    const pass = $("passphrase").value;
    if (!pass)
      return;
    $("unlockBtn").disabled = true;
    try {
      const sealed = findFile(scanData.tree, "keystore.sealed");
      if (!sealed)
        throw new Error("keystore.sealed introuvable dans " + scanData.root + " \u2014 exportez-le depuis l'app Android (Param\xE8tres)");
      const bytes = await fetchFile(sealed.path);
      sealedTrace = traceFeatures(await unsealKeystore(bytes, pass));
      passphrase = pass;
      sealedMtime = sealed.mtime;
      setStatus(`D\xE9verrouill\xE9 \u2714 \u2014 ${sealedTrace.length} point(s) dans la trace scell\xE9e (${sealed.path})`, "ok");
      drawFeatures(sealedTrace);
    } catch (e) {
      setStatus("\xC9chec du d\xE9verrouillage : " + e.message, "err");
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
    setStatus(`${features.length} point(s) import\xE9(s) depuis ${file.name}`, "ok");
  }
  function setStatus(msg, cls) {
    const s = $("unlockStatus");
    s.textContent = msg;
    s.className = "status " + (cls || "");
  }
  $("unlockBtn").onclick = unlock;
  $("refreshBtn").onclick = refreshScan;
  $("geojsonFile").onchange = (e) => e.target.files[0] && importGeojson(e.target.files[0]);
  refreshScan();
  setInterval(refreshScan, 3e4);
})();
