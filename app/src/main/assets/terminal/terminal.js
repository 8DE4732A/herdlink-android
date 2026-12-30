(() => {
  "use strict";
  const box = document.getElementById("terminal");
  // Ready is also returned directly to Android's evaluateJavascript callback.
  // The renderer therefore does not depend on a bridge event/RAF being delivered.
  const bridge = message => {
    try { window.HerdLink.postMessage(JSON.stringify(message)); } catch (_) { /* native bootstrap is a second path */ }
  };
  window.addEventListener("error", () => bridge({type: "display.error"}));
  let term = null;
  let writable = false;
  let lastSize = null;
  let nativeWidth = 640;
  let nativeHeight = 400;
  let lastReady = null;
  let receiveSequence = 0;
  let ack = null;
  let resizeTimer;

  function measure() {
    box.style.width = "";
    box.style.height = "";
    // Android WebViews can finish loading while CSS reports 0x0. Give xterm
    // an explicit native-derived viewport before opening, with a bounded
    // default if the view has not been measured yet.
    if (box.clientWidth < 100) box.style.width = nativeWidth + "px";
    if (box.clientHeight < 60) box.style.height = nativeHeight + "px";
    const width = box.clientWidth >= 100 ? box.clientWidth : nativeWidth;
    const height = box.clientHeight >= 60 ? box.clientHeight : nativeHeight;
    const canvas = document.createElement("canvas");
    const ctx = canvas.getContext("2d");
    if (ctx) ctx.font = "13px monospace";
    const charWidth = ctx ? ctx.measureText("M").width || 8 : 8;
    return {
      cols: Math.max(20, Math.min(300, Math.floor((width - 16) / charWidth))),
      rows: Math.max(5, Math.min(120, Math.floor((height - 8) / 15)))
    };
  }
  function fit() {
    if (!term) return;
    const size = measure();
    const key = size.cols + "x" + size.rows;
    if (lastSize !== key) {
      lastSize = key;
      if (writable) bridge({type: "resize", cols: size.cols, rows: size.rows});
    }
  }
  function scheduleFit() {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(fit, 125);
  }
  window.setWritable = function(enabled) {
    writable = enabled === true;
    if (term) term.options.disableStdin = !writable;
  };
  window.herdlinkInitialize = function(cssWidth, cssHeight, canWrite) {
    try {
      if (Number.isFinite(cssWidth) && cssWidth >= 100) nativeWidth = Math.min(2400, Math.floor(cssWidth));
      if (Number.isFinite(cssHeight) && cssHeight >= 60) nativeHeight = Math.min(1800, Math.floor(cssHeight));
      window.setWritable(canWrite);
      if (term) {
        fit();
        return lastReady;
      }
      if (typeof Terminal !== "function" || !box) throw new Error("renderer unavailable");
      const size = measure();
      term = new Terminal({
        cols: size.cols, rows: size.rows,
        fontFamily: "monospace", fontSize: 13, lineHeight: 1.15,
        cursorBlink: false, disableStdin: !writable, scrollback: 2000,
        theme: { background: "#0b1212", foreground: "#dce4dc", cursor: "#a7d7b6" },
        allowProposedApi: false
      });
      term.open(box);
      term.refresh(0, term.rows - 1);
      lastSize = size.cols + "x" + size.rows;
      lastReady = {type: "ready", cols: size.cols, rows: size.rows};
      term.onData(data => { if (writable) bridge({type: "input", data}); });
      if (typeof ResizeObserver === "function") {
        const observer = new ResizeObserver(scheduleFit);
        observer.observe(box);
      }
      window.addEventListener("resize", scheduleFit);
      bridge(lastReady);
      return lastReady;
    } catch (_) {
      const error = {type: "display.error"};
      bridge(error);
      return error;
    }
  };
  // The Java-side initialization callback is primary. This optional timer is
  // independent of requestAnimationFrame, ResizeObserver and CSS layout.
  setTimeout(() => {
    if (!term) window.herdlinkInitialize(window.innerWidth || 640, window.innerHeight || 400, false);
  }, 700);
  window.receiveOutput = function(encoded, width, height, sequence) {
    try {
      if (!term) return false;
      if (Number.isInteger(width) && Number.isInteger(height) && width >= 20 && width <= 300 && height >= 5 && height <= 120 &&
          (term.cols !== width || term.rows !== height)) term.resize(width, height);
      receiveSequence = Number.isInteger(sequence) ? sequence : receiveSequence + 1;
      const currentSequence = receiveSequence;
      const binary = atob(encoded);
      const bytes = Uint8Array.from(binary, ch => ch.charCodeAt(0));
      term.write(bytes, () => {
        const buffer = term.buffer.active;
        let visible = false;
        for (let row = 0; row < term.rows; row++) {
          const line = buffer.getLine(buffer.viewportY + row);
          if (line && line.translateToString(true).trim().length) { visible = true; break; }
        }
        term.refresh(0, term.rows - 1);
        ack = {type: "ack", visible, sequence: currentSequence};
        bridge(ack);
      });
      return true;
    } catch (_) {
      bridge({type: "display.error"});
      return false;
    }
  };
  // Some Android WebViews intermittently delay WebMessageListener callbacks.
  // Native checks the same numbered acknowledgement if a write is outstanding.
  window.herdlinkGetAck = () => ack;
})();
