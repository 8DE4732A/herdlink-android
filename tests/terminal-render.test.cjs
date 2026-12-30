const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const script = fs.readFileSync(path.join(__dirname, '../app/src/main/assets/terminal/terminal.js'), 'utf8');

function fixture() {
  const messages = [], frames = [], timers = [];
  let resizeObserver, instance;
  const box = {clientWidth: 0, clientHeight: 0};
  class Terminal {
    constructor(options) {
      instance = this; this.options = options; this.cols = 80; this.rows = 24;
      this.text = '';
      this.buffer = {active: {viewportY: 0, getLine: row => ({translateToString: () => row ? '' : this.text})}};
    }
    open() {}
    resize(cols, rows) { this.cols = cols; this.rows = rows; }
    write(bytes, ack) { this.text = Buffer.from(bytes).toString('utf8'); ack(); }
    onData(fn) { this.input = fn; }
  }
  const window = {HerdLink: {postMessage: msg => messages.push(JSON.parse(msg))}, addEventListener() {}};
  const document = {getElementById: () => box, createElement: () => ({getContext: () => ({measureText: () => ({width: 8})})})};
  vm.runInNewContext(script, {window, document, Terminal, Uint8Array, Number, atob,
    ResizeObserver: class {constructor(fn){resizeObserver = fn;} observe() {}},
    requestAnimationFrame: fn => frames.push(fn), setTimeout: fn => {timers.push(fn); return timers.length;}, clearTimeout() {}});
  const layout = (w,h) => {box.clientWidth=w; box.clientHeight=h; resizeObserver(); timers.shift()();};
  return {messages, frames, instance, window, layout};
}

test('waits for measured viewport rather than establishing tiny observer', () => {
  const f = fixture(); f.frames.shift()();
  assert.deepEqual(f.messages, []);
  f.layout(360,720);
  assert.deepEqual(f.messages, [{type:'ready', cols:43, rows:47}]);
  f.layout(360,700);
  assert.equal(f.messages.length, 1, 'read-only resize must not change host or renderer geometry');
});

test('applies remote ANSI frame dimensions and reports visible output', () => {
  const f = fixture(); f.layout(360,720);
  assert.equal(f.window.receiveOutput(Buffer.from('HERDLINK_TEST').toString('base64'),120,60), true);
  assert.equal(f.instance.cols, 120); assert.equal(f.instance.rows, 60);
  assert.deepEqual(f.messages.at(-1), {type:'ack', visible:true});
  f.layout(360,600);
  assert.equal(f.instance.cols, 120); assert.equal(f.instance.rows, 60);
  assert.equal(f.window.receiveOutput(Buffer.from('   ').toString('base64'),120,60), true);
  assert.deepEqual(f.messages.at(-1), {type:'ack', visible:false});
  f.window.setWritable(true); f.layout(400,700);
  assert.equal(f.messages.at(-1).type,'resize');
  f.instance.input('x'); assert.deepEqual(f.messages.at(-1), {type:'input', data:'x'});
});

test('reports failed output decode instead of stalling indefinitely', () => {
  const f = fixture(); f.layout(360,720);
  assert.equal(f.window.receiveOutput('not valid base64#',120,60),false);
  assert.deepEqual(f.messages.at(-1), {type:'display.error'});
});
