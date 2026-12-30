const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const script = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/terminal/terminal.js'), 'utf8');
const plain = object => JSON.parse(JSON.stringify(object));

function fixture({bridge = true, terminal = true} = {}) {
  const messages = [], timers = [];
  const box = {clientWidth: 0, clientHeight: 0, style: {}};
  let resizeObserver, instance;
  class Terminal {
    constructor(options) {
      instance = this; this.options = options; this.cols = options.cols || 80; this.rows = options.rows || 24;
      this.text = '';
      this.buffer = {active: {viewportY: 0, getLine: row => ({translateToString: () => row ? '' : this.text})}};
    }
    open() {}
    refresh() {}
    resize(cols, rows) { this.cols = cols; this.rows = rows; }
    write(bytes, ack) { this.text = Buffer.from(bytes).toString('utf8'); ack(); }
    onData(fn) { this.input = fn; }
  }
  const window = {addEventListener() {}};
  if (bridge) window.HerdLink = {postMessage: msg => messages.push(JSON.parse(msg))};
  const document = {getElementById: () => box, createElement: () => ({getContext: () => ({measureText: () => ({width: 8})})})};
  vm.runInNewContext(script, {window, document, Terminal: terminal ? Terminal : undefined, Uint8Array, Number, atob,
    ResizeObserver: class {constructor(fn){resizeObserver = fn;} observe() {}},
    // Deliberately omit requestAnimationFrame: a native bootstrap must not depend on it.
    setTimeout: fn => {timers.push(fn); return timers.length;}, clearTimeout() {}});
  const initialize = (w,h,writable=false) => plain(window.herdlinkInitialize(w,h,writable));
  const layout = (w,h,writable=false) => {box.clientWidth=w; box.clientHeight=h; return initialize(w,h,writable);};
  return {messages, timers, get instance(){return instance;}, window, box, initialize, layout, resizeObserver:()=>resizeObserver};
}

test('native bootstrap succeeds with zero CSS measurement and no RAF; is idempotent', () => {
  const f = fixture();
  const ready = f.initialize(360,720);
  assert.deepEqual(ready, {type:'ready', cols:43, rows:47});
  assert.equal(f.box.style.width,'360px');
  assert.equal(f.box.style.height,'720px');
  assert.deepEqual(f.messages, [ready]);
  assert.deepEqual(f.initialize(360,720), ready);
  assert.equal(f.messages.length, 1, 'no duplicate ready');
  f.layout(360,700);
  assert.equal(f.messages.length, 1, 'read-only resize must not change host geometry');
});

test('native JSON ready works even without a WebMessageListener callback', () => {
  const f = fixture({bridge:false});
  const ready = f.initialize(0,0);
  assert.equal(ready.type, 'ready');
  assert.ok(ready.cols >= 40 && ready.rows >= 20);
  assert.ok(f.instance);
  assert.equal(f.messages.length,0);
  assert.equal(f.window.receiveOutput(Buffer.from('HELLO').toString('base64'),80,24,17),true);
  assert.deepEqual(plain(f.window.herdlinkGetAck()),{type:'ack',visible:true,sequence:17});
});

test('fallback timer can bootstrap when neither native measurement nor RAF fires', () => {
  const f = fixture();
  f.timers.shift()();
  assert.equal(f.messages[0].type,'ready');
  assert.ok(f.messages[0].cols>=40);
  assert.ok(f.instance);
});

test('applies remote ANSI frame dimensions and reports visible output by sequence', () => {
  const f = fixture(); f.layout(360,720);
  assert.equal(f.window.receiveOutput(Buffer.from('HERDLINK_TEST').toString('base64'),120,60,1), true);
  assert.equal(f.instance.cols, 120); assert.equal(f.instance.rows, 60);
  assert.deepEqual(f.messages.at(-1), {type:'ack', visible:true,sequence:1});
  assert.deepEqual(plain(f.window.herdlinkGetAck()), f.messages.at(-1));
  f.layout(360,600);
  assert.equal(f.instance.cols, 120); assert.equal(f.instance.rows, 60);
  assert.equal(f.window.receiveOutput(Buffer.from('   ').toString('base64'),120,60,2), true);
  assert.deepEqual(f.messages.at(-1), {type:'ack', visible:false,sequence:2});
  f.layout(400,700,true);
  assert.equal(f.messages.at(-1).type,'resize');
  f.instance.input('x'); assert.deepEqual(f.messages.at(-1), {type:'input', data:'x'});
});

test('reports missing renderer scripts and failed output decode clearly', () => {
  const missing = fixture({terminal:false});
  assert.deepEqual(missing.initialize(360,720),{type:'display.error'});
  const f = fixture(); f.layout(360,720);
  assert.equal(f.window.receiveOutput('not valid base64#',120,60,1),false);
  assert.deepEqual(f.messages.at(-1), {type:'display.error'});
});
