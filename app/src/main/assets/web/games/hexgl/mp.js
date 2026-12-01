/* LocalShare: live ghost race for HexGL (only active with ?mp=1, i.e. inside a Games-hub room).
   Talks to the hub page with postMessage; the hub relays it through the room. Other players show up as coloured ghost ships. */
(function () {
  if (!/[?&]mp=1/.test(location.search)) return;
  var ghosts = {}, goWaiting = false, started = false, sentFin = false, tick = 0;
  var post = function (m) { try { parent.postMessage(m, "*"); } catch (e) {} };
  var hue = function (id) { var h = 0; for (var i = 0; i < id.length; i++) h = (h * 31 + id.charCodeAt(i)) % 360; return h; };
  var rgb = function (id) { var h = hue(id) / 360, f = function (n) { var k = (n + h * 12) % 12; return 0.55 - 0.45 * Math.max(-1, Math.min(k - 3, Math.min(9 - k, 1))); }; return (Math.round(f(0) * 255) << 16) | (Math.round(f(8) * 255) << 8) | Math.round(f(4) * 255); };
  window.__mp = {
    ghosts: ghosts,
    ready: function () {
      var w = document.createElement("div"); w.id = "mpwait";
      w.style.cssText = "position:fixed;inset:0;z-index:99999;background:#000 url(css/bg.jpg) center/cover;color:#fff;display:flex;align-items:center;justify-content:center;font:bold 28px sans-serif;text-align:center";
      w.textContent = "Ready — waiting for the host to start the race"; document.body.appendChild(w);
      post({ mp: "ready" }); if (goWaiting) go();
    }
  };
  function go() {
    if (!window.__mpStart) { goWaiting = true; return; }
    var w = document.getElementById("mpwait"); if (w) w.remove();
    goWaiting = false; started = true; sentFin = false; window.__mpStart(); window.__mpStart = null;
  }
  function ghost(id) {
    var g = ghosts[id], H = window.hexGL;
    if (g) return g;
    var sc = H && H.manager && H.manager.get("game") && H.manager.get("game").scene, ship = H && H.components && H.components.shipControls && H.components.shipControls.mesh;
    if (!sc || !ship) return null;
    var m = new THREE.Mesh(ship.geometry, new THREE.MeshBasicMaterial({ color: rgb(id) }));
    m.matrixAutoUpdate = false; m.frustumCulled = false;
    sc.add(m);
    g = ghosts[id] = { m: m, cur: null, to: null };
    return g;
  }
  addEventListener("message", function (ev) {
    var d = ev.data; if (!d || !d.mp) return;
    if (d.mp === "go") go();
    else if (d.mp === "p") { var g = ghost(d.id); if (g && d.m && d.m.length === 16) { g.to = d.m; if (!g.cur) g.cur = d.m.slice(); } }
    else if (d.mp === "keep") {
      for (var id in ghosts) if (d.ids.indexOf(id) < 0) { var sc = window.hexGL.manager.get("game").scene; sc.remove(ghosts[id].m); delete ghosts[id]; }
    }
  });
  // smooth the 10 Hz updates every frame, and send our own pose
  (function loop() {
    requestAnimationFrame(loop);
    for (var id in ghosts) {
      var g = ghosts[id]; if (!g.to) continue;
      for (var i = 0; i < 16; i++) g.cur[i] += (g.to[i] - g.cur[i]) * 0.3;
      g.m.matrix.elements.set ? g.m.matrix.elements.set(g.cur) : (g.m.matrix.elements = g.cur.slice());
      g.m.matrixWorldNeedsUpdate = true;
    }
  })();
  setInterval(function () {
    var H = window.hexGL; if (!started || !H || !H.components || !H.components.shipControls || !H.gameplay) return;
    var gp = H.gameplay, mesh = H.components.shipControls.mesh;
    if (!mesh) return;
    var m = Array.prototype.slice.call(mesh.matrix.elements);
    for (var i = 0; i < 16; i++) m[i] = Math.round(m[i] * 1000) / 1000;
    if (!sentFin) post({ mp: "pos", m: m, lap: gp.lap });
    if (!sentFin && gp.finishTime != null && gp.result === gp.results.FINISH) { sentFin = true; post({ mp: "fin", ms: Math.round(gp.finishTime) }); }
    else if (!sentFin && gp.result === gp.results.DESTROYED) { sentFin = true; post({ mp: "fin", ms: -1 }); }
  }, 100);
})();
