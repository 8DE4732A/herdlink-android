(() => {
  "use strict";
  const box = document.getElementById("terminal");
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
  const bridge = function(message) { window.HerdLink.postMessage(JSON.stringify(message)); };
  let writable = false;
  function fit(kind) {
    const ctx = document.createElement("canvas").getContext("2d");
    ctx.font = "13px monospace";
    const charWidth = ctx.measureText("M").width || 8;
    const cols = Math.max(20, Math.min(300, Math.floor((box.clientWidth - 16) / charWidth)));
    const rows = Math.max(5, Math.min(120, Math.floor((box.clientHeight - 8) / 15)));
    if (term.cols !== cols || term.rows !== rows) term.resize(cols, rows);
    bridge({type: kind, cols, rows});
  }
  window.setWritable = function(enabled) {
    writable = enabled === true;
    term.options.disableStdin = !writable;
  };
  window.receiveOutput = function(encoded) {
    const binary = atob(encoded);
    const bytes = Uint8Array.from(binary, ch => ch.charCodeAt(0));
    term.write(bytes, () => bridge({type: "ack"}));
  };
  term.onData(data => {
    if (writable) bridge({type: "input", data});
  });
  let resizeTimer;
  const observer = new ResizeObserver(() => {
    clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => fit("resize"), 125);
  });
  observer.observe(box);
  fit("ready");
})();
