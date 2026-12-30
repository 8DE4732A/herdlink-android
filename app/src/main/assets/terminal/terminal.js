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
  let screen = null;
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
  // xterm parses ANSI, but Android paints the actual screen. Using the
  // buffer rather than DOM/canvas pixels avoids vendor WebView compositing
  // bugs and stale viewport/scrollback positions.
  const palette = [0x000000,0xcd0000,0x00cd00,0xcdcd00,0x0000ee,0xcd00cd,0x00cdcd,0xe5e5e5,
    0x7f7f7f,0xff0000,0x00ff00,0xffff00,0x5c5cff,0xff00ff,0x00ffff,0xffffff];
  function paletteColor(n) {
    if (n < 16) return palette[n];
    if (n < 232) {
      const k=n-16, v=x=>x===0?0:55+x*40;
      return (v(Math.floor(k/36))<<16)|(v(Math.floor(k/6)%6)<<8)|v(k%6);
    }
    const v=8+(n-232)*10; return (v<<16)|(v<<8)|v;
  }
  function cellColor(cell, foreground) {
    if (foreground ? cell.isFgRGB() : cell.isBgRGB()) return foreground ? cell.getFgColor() : cell.getBgColor();
    if (foreground ? cell.isFgPalette() : cell.isBgPalette()) return paletteColor(foreground ? cell.getFgColor() : cell.getBgColor());
    return foreground ? 0xdce4dc : 0x0b1212;
  }
  function captureScreen(sequence) {
    const b = term.buffer.active;
    const top = Number.isInteger(b.baseY) ? b.baseY : b.viewportY;
    const cursorRow = Math.max(0, Math.min(term.rows-1, b.cursorY || 0));
    let text = "", spans = [], visible = false, firstRow = -1, firstColumn = 0;
    const cellRef = b.getNullCell?.();
    for (let row = 0; row < term.rows; row++) {
      if (row) text += "\n";
      const line = b.getLine(top + row);
      if (!line) continue;
      const actual = line.translateToString(true, 0, term.cols);
      if (actual.trim().length) {
        visible = true;
        if (firstRow < 0) { firstRow = row; firstColumn = actual.search(/\S/); }
      }
      if (typeof line.getCell !== "function") { text += actual; continue; }
      let run = null;
      for (let col=0; col<term.cols; col++) {
        const cell = line.getCell(col,cellRef);
        if (!cell) break;
        if (cell.getWidth() === 0) continue;
        let fg=cellColor(cell,true), bg=cellColor(cell,false);
        if (cell.isInverse()) [fg,bg]=[bg,fg];
        if (cell.isInvisible()) fg=bg;
        const flags=(cell.isBold()?1:0)|(cell.isItalic()?2:0)|(cell.isUnderline()?4:0);
        const chars=cell.getChars()||" ";
        const start=text.length; text+=chars;
        if (run && run[2]===fg && run[3]===bg && run[4]===flags) run[1]=text.length;
        else {
          run=[start,text.length,fg,bg,flags];
          if (spans.length<4096 && (fg!==0xdce4dc||bg!==0x0b1212||flags)) spans.push(run);
        }
      }
    }
    // Bound IPC even for malicious or pathological terminal output. Plain
    // text remains available if ANSI style metadata is too large.
    if (text.length>65536) throw new Error("terminal screen exceeds limit");
    return {sequence, text, spans, visible, cursorRow, cursorColumn: b.cursorX || 0, firstRow, firstColumn, cols: term.cols};
  }
  window.herdlinkGetScreen = sequence => screen?.sequence === sequence ? screen : null;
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
        try {
          screen = captureScreen(currentSequence);
          term.refresh(0, term.rows - 1);
          ack = {type: "ack", visible: screen.visible, sequence: currentSequence};
          bridge(ack);
        } catch (_) { bridge({type:"display.error"}); }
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
