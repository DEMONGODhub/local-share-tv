if (!Detector.webgl) {
	Detector.addGetWebGLMessage();
	document.querySelector("#game-ui").className = "hidden";
} else {
	window.gameInstance = window.game.core();
	window.gameInstance.init({
		domContainer: document.querySelector("#game"),
		cameraSizeConstraint: {
			height: window.matchMedia("(pointer:coarse),(max-height:560px)").matches ? 56 : 110
		}
	});
}
// browsers block music until the first tap or key
["pointerdown", "keydown"].forEach(function (t) {
	addEventListener(t, function () { try { var p = window.gameInstance.audio.music.play(); if (p && p.catch) p.catch(function () {}); } catch (e) {} }, { once: true });
});
