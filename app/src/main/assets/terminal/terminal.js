(() => {
  "use strict";
  const box = document.getElementById("terminal");
  const bridge = message => window.HerdLink.postMessage(JSON.stringify(message));
  window.addEventListener("error", () => bridge({type: "display.error"}));
  const term = new Terminal({
    fontFamily: "monospace",
    fontSize: 13,
    lineHeight: 1.15,
    cursorBlink: false,
    disableStdin: true,
    scrollback: 2000,
    theme: { background: "#0b1212", foreground: "#dce4dc", cursor: "#a7d7b6" },
    allowProposedApi: false
  });
  term.open(box);
  let writable = false;
  let ready = false;
  let lastSize = null;
  function fit() {
    // The initial WebView layout can be 0×0. A 20×5 observer established here
    // would permanently crop an existing desktop PTY to its upper-left cells.
    if (box.clientWidth < 100 || box.clientHeight < 60) return;
    const ctx = document.createElement("canvas").getContext("2d");
    if (!ctx) return;
    ctx.font = "13px monospace";
    const charWidth = ctx.measureText("M").width || 8;
    const cols = Math.max(20, Math.min(300, Math.floor((box.clientWidth - 16) / charWidth)));
    const rows = Math.max(5, Math.min(120, Math.floor((box.clientHeight - 8) / 15)));
    const size = `${cols}x${rows}`;
    if (lastSize === size && ready) return;
    lastSize = size;
    if (!ready) {
      ready = true;
      term.resize(cols, rows);
      bridge({type: "ready", cols, rows});
    } else if (writable) {
      // Only a controller may change host dimensions. Wait for its frame
      // dimensions before resizing the renderer; ANSI coordinates are remote.
      bridge({type: "resize", cols, rows});
    }
  }
  window.setWritable = function(enabled) {
    writable = enabled === true;
    term.options.disableStdin = !writable;
  };
  window.receiveOutput = function(encoded, width, height) {
    try {
      if (Number.isInteger(width) && Number.isInteger(height) && width >= 20 && width <= 300 && height >= 5 && height <= 120 &&
          (term.cols !== width || term.rows !== height)) term.resize(width, height);
      const binary = atob(encoded);
      const bytes = Uint8Array.from(binary, ch => ch.charCodeAt(0));
      term.write(bytes, () => {
        const buffer = term.buffer.active;
        let visible = false;
        for (let row = 0; row < term.rows; row++) {
          const line = buffer.getLine(buffer.viewportY + row);
          if (line && line.translateToString(true).trim().length) { visible = true; break; }
        }
        bridge({type: "ack", visible});
      });
      return true;
    } catch (_) {
      bridge({type: "display.error"});
      return false;
    }
  };
  term.onData(data => {
    if (writable) bridge({type: "input", data});
  });
  let resizeTimer;
  function scheduleFit() {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(fit, 125);
  }
  if (typeof ResizeObserver === "function") {
    const observer = new ResizeObserver(scheduleFit);
    observer.observe(box);
  }
  window.addEventListener("resize", scheduleFit);
  requestAnimationFrame(fit);
})();
