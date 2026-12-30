// Protocol tests use a host peer; Android SO_PEERCRED and SELinux require device coverage.
import test from 'node:test';
import assert from 'node:assert/strict';
import net from 'node:net';
import { once } from 'node:events';
import { createRequire } from 'node:module';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
const cli = fileURLToPath(new URL('../app-shell/app/src/main/assets/android-bridge', import.meta.url));
const { run } = createRequire(import.meta.url)(cli);
const endpoint = 'dsh-' + 'a'.repeat(32);
const result = { label: '示例' };
async function invoke(args, response, check = () => {}) {
  let output = '';
  const server = net.createServer(socket => {
    socket.on('error', () => {});
    let input = '';
    socket.on('data', chunk => {
      input += chunk;
      if (!input.includes('\n')) return;
      assert.equal(input.indexOf('\n'),input.length-1);
      const req = JSON.parse(input);
      assert.deepEqual(Object.keys(req).sort(), ['id','method','params']);
      assert.ok(typeof req.id === 'string' && req.id.length);
      check(req);
      const wire = Buffer.from(response(req));
      socket.write(wire.subarray(0,2)); socket.end(wire.subarray(2));
    });
  });
  server.listen(0, '127.0.0.1'); await once(server, 'listening');
  try {
    const code = await run(args, endpoint, path => {
      assert.equal(path, '\0' + endpoint);
      return net.connect(server.address().port, '127.0.0.1');
    }, s => { output += s; });
    return [code, JSON.parse(output)];
  } finally { server.close(); }
}
const ok = req => JSON.stringify({id:req.id,ok:true,result})+'\n';
test('allowed bridge methods: positional and --json object have the same wire shape', async () => {
  for (const [method, positional, params] of [
    ['files.pick',[],{}],['files.list',[],{}],['device.info',[],{}],['battery.info',[],{}],
    ...['fs.stat','fs.hash','pkg.parse','pkg.installApk'].map(m => [m,['item-1'],{handle:'item-1'}]),
    ['pkg.installSplits',['one','two'],{handles:['one','two']}],['pkg.status',['42'],{sessionId:42}]
  ]) for (const args of [[method,...positional],[method,'--json',JSON.stringify(params)]]) {
    const [code, obj] = await invoke(args, ok, r => {
      assert.equal(r.method,method); assert.deepEqual(r.params,params);
    });
    assert.equal(code,0); assert.deepEqual(obj.result,result);
  }
});
test('usage/schema rejection: no connection or side effects', async () => {
  for (const args of [[],['no.method'],['device.info','extra'],['battery.info','extra'],['battery.info','--json','{"write":true}'],['fs.stat','/data/private'],
    ['fs.hash','--json','{"path":"/a"}'],['device.info','--json','null'],['fs.hash','--json','{'],
    ['pkg.status','2147483648'],['pkg.installSplits','a','a'],['pkg.status','--json','{"sessionId":"42"}']]) {
    let output = '', connected = false;
    assert.equal(await run(args,endpoint,()=>{connected=true},s=>{output+=s}),2);
    assert.equal(connected,false); assert.equal(JSON.parse(output).ok,false);
  }
});
test('remote application error exits 1, unavailable/malformed/oversize/wrong id exit 2', async () => {
  const [code,v] = await invoke(['device.info'],r=>JSON.stringify({id:r.id,ok:false,error:'java.io.IOException: busy'})+'\n');
  assert.equal(code,1); assert.equal(v.error,'java.io.IOException: busy');
  for (const reply of [()=>'',()=>'{',()=> 'x'.repeat(262145),()=> '{"id":"wrong","ok":true,"result":{}}\n']) {
    assert.equal((await invoke(['device.info'],reply))[0],2);
  }
});
test('runtime bash -c invokes node via sourced function, without direct exec of app-data file', () => {
  const p = spawnSync('/bin/bash',['--noprofile','--norc','-c','type -t android-bridge && android-bridge device.info --json "{}"'],{
    env:{PATH:process.execPath.slice(0,process.execPath.lastIndexOf('/'))+':'+process.env.PATH,
      HOME:process.env.HOME,BASH_ENV:cli,ANDROID_BRIDGE_SOCKET:''},stdio:['ignore','pipe','pipe'],encoding:'utf8'});
  assert.equal(p.status,2,p.stderr || p.stdout); assert.match(p.stdout,/^function\n/);
  assert.equal(JSON.parse(p.stdout.slice(9)).error,'bridge_unavailable');
});
