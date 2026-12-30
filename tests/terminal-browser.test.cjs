const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const http = require('node:http');
const {spawn, spawnSync} = require('node:child_process');

const chrome = ['google-chrome', 'chromium', 'chromium-browser'].find(name => {
    const result = spawnSync(name, ['--version'], {encoding:'utf8'});
    return result.status === 0 && /Chrome|Chromium/.test(result.stdout || '');
});

test('native bootstrap with zero CSS measurements paints Herdr-style ANSI in actual Chromium',
  {skip: !chrome && !process.env.CI}, async () => {
    assert.ok(chrome, 'CI requires a Chromium browser');
    const root = path.join(__dirname, '..');
    const dir = path.join(root, 'app/src/main/assets/terminal');
    const npmDir = path.join(root,'node_modules/@xterm/xterm');
    const html = fs.readFileSync(path.join(dir,'index.html'),'utf8').replace('<script src="xterm.js"', '<script src="test-bridge.js"></script>\n<script src="xterm.js"');
    const ansi = Buffer.from('\x1b[?2026h\x1b[?25l\x1b]8;;\x1b\\\x1b[2J\x1b[1;1H\x1b[38;2;220;230;220mHERDLINK_TEST\x1b[0m\x1b[?2026l').toString('base64');
    const bridge = `window.HerdLink={postMessage(raw){const msg=JSON.parse(raw);if(msg.type==='ready'){
      window.receiveOutput('${ansi}',120,60,42);
    }else if(msg.type==='ack'&&msg.visible&&msg.sequence===42){
      document.body.dataset.ack='visible';
    }else if(msg.type==='display.error'){document.body.dataset.test='error';}}};
      window.addEventListener('DOMContentLoaded',()=>{
        const box=document.getElementById('terminal');
        Object.defineProperty(box,'clientWidth',{configurable:true,get:()=>0});
        Object.defineProperty(box,'clientHeight',{configurable:true,get:()=>0});
        const ready=window.herdlinkInitialize(360,720,false);
        delete box.clientWidth; delete box.clientHeight;
        if(ready?.type==='ready'&&ready.cols>=20&&ready.rows>=20)document.body.dataset.native='ready';
        // Check the Android-native polling path as well as the bridge event.
        // DOM paint may occur after the write callback under virtual time.
        const poll=setInterval(()=>{
          const ack=window.herdlinkGetAck?.();
          if(ack?.sequence===42&&ack.visible){
            const screen=window.herdlinkGetScreen(42);
            if(screen?.text.includes('HERDLINK_TEST')&&screen.spans.some(s=>s[2]===0xdce6dc)){
              document.body.dataset.nativeScreen='visible';
            }
            document.body.dataset.ack='visible';
            clearInterval(poll);
          }
        },50);
      });`;
    const assets = {
      '/': [html,'text/html'], '/index.html':[html,'text/html'],
      '/test-bridge.js':[bridge,'text/javascript'],
      '/xterm.js':[fs.readFileSync(path.join(npmDir,'lib/xterm.js')),'text/javascript'],
      '/xterm.css':[fs.readFileSync(path.join(npmDir,'css/xterm.css')),'text/css'],
      '/terminal.js':[fs.readFileSync(path.join(dir,'terminal.js')),'text/javascript'],
      '/terminal.css':[fs.readFileSync(path.join(dir,'terminal.css')),'text/css'],
    };
    const server = http.createServer((req,res)=>{const a=assets[req.url];if(!a){res.writeHead(404);res.end();return;}res.writeHead(200,{'Content-Type':a[1]});res.end(a[0]);});
    await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
    try {
      const stdout = await new Promise((resolve,reject)=>{
        const proc=spawn(chrome,['--headless','--no-sandbox','--disable-dev-shm-usage','--disable-gpu','--window-size=420,850','--virtual-time-budget=6000','--dump-dom',`http://127.0.0.1:${server.address().port}/`]);
        let out='',errors='';proc.stdout.on('data',d=>out+=d);proc.stderr.on('data',d=>errors+=d);
        const timer=setTimeout(()=>proc.kill('SIGKILL'),25000);
        proc.on('error',reject);proc.on('close',code=>{clearTimeout(timer);if(code===0)resolve(out);else reject(new Error(`Chrome exited ${code}: ${errors.slice(-500)}`));});
      });
      assert.match(stdout,/data-native="ready"/, 'native bootstrap did not establish viewport');
      assert.match(stdout,/data-native-screen="visible"/, 'native screen output and ANSI color missing');
      assert.match(stdout,/data-ack="visible"/, 'numbered renderer acknowledgment missing');
      assert.match(stdout,/class="xterm-rows"[^>]*>[\s\S]*?<span[^>]*>HERDLINK_TEST<\/span>/,
        'terminal marker did not appear in the painted xterm rows');
    } finally {server.close();}
  });
