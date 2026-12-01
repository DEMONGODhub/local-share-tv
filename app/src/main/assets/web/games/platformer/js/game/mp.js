/* LocalShare room race (?mp=1): everyone climbs the same seeded level, other players show as ghosts.
   Falling ends your run; the highest height wins. */
(function () {
	if (!/[?&]mp=1/.test(location.search)) return;
	var gi = window.gameInstance, go = false, gh = window.__mpg = {}, seed = 777, box, P = function (o) { try { parent.postMessage(o, "*"); } catch (e) {} };
	if (!gi) return;
	Math.random = function () { seed = (seed * 16807) % 2147483647; return (seed - 1) / 2147483646; };
	var st = document.createElement("style");
	st.textContent = "#game-ui-infobox-gameover,#game-ui-infobox-keyboard,#game-ui-infobox-help{display:none!important}";
	document.head.appendChild(st);
	box = document.createElement("div");
	box.style.cssText = "position:fixed;left:0;right:0;top:35%;text-align:center;color:#fff;font:bold 26px sans-serif;text-shadow:0 2px 6px #000;z-index:99;pointer-events:none";
	document.body.appendChild(box);
	var say = function (t) { box.textContent = t; };
	say("Ready — waiting for the host to start");
	var blk = function (e) { if (!go) { e.stopImmediatePropagation(); e.preventDefault(); } };
	addEventListener("keydown", blk, true); addEventListener("keyup", blk, true);
	var d0 = gi.destroy;
	gi.destroy = function () {
		if (go) { go = false; var s = gi.level.score | 0; P({ mp: "fin", ms: s }); say("You fell — height " + s); }
		return d0.apply(this, arguments);
	};
	var col = function (id) { var h = 0; for (var i = 0; i < id.length; i++) h = (h * 31 + id.charCodeAt(i)) | 0; return new THREE.Color().setHSL(Math.abs(h % 360) / 360, 0.8, 0.6); };
	addEventListener("message", function (ev) {
		var d = ev.data; if (!d || !d.mp) return;
		if (d.mp === "go") { go = true; say("GO!"); setTimeout(function () { if (go) say(""); }, 900); }
		else if (d.mp === "p" && Array.isArray(d.m) && d.id) { var g = gh[d.id]; if (!g) g = gh[d.id] = { id: d.id, t: [0, 0, 0] }; g.t = [+d.m[0] || 0, +d.m[1] || 0, +d.m[2] || 0]; }
		else if (d.mp === "keep" && Array.isArray(d.ids)) for (var k in gh) if (d.ids.indexOf(k) < 0) { if (gh[k].m && gh[k].m.parent) gh[k].m.parent.remove(gh[k].m); delete gh[k]; }
	});
	setInterval(function () {
		var p = gi.player && gi.player.mesh, sc = p && p.parent, k, g;
		if (!sc) return;
		for (k in gh) {
			g = gh[k];
			if (!g.m) { g.m = new THREE.Mesh(p.geometry ? p.geometry : new THREE.SphereGeometry(8, 8, 8), new THREE.MeshBasicMaterial({ color: col(k), transparent: true, opacity: 0.55 })); g.m.position.set(g.t[0], g.t[1], g.t[2]); }
			if (g.m.parent !== sc) sc.add(g.m);
			g.m.position.x += (g.t[0] - g.m.position.x) * 0.3; g.m.position.y += (g.t[1] - g.m.position.y) * 0.3; g.m.position.z += (g.t[2] - g.m.position.z) * 0.3;
		}
	}, 33);
	setInterval(function () {
		var p = gi.player && gi.player.mesh;
		if (go && p) { P({ mp: "pos", m: [Math.round(p.position.x), Math.round(p.position.y), Math.round(p.position.z)], lap: gi.level.score | 0 }); say(""); }
	}, 100);
	P({ mp: "ready" });
})();
