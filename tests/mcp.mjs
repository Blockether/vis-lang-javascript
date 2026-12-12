// Exercise the installed native worker, not a mock host. Run with an isolated VIS_HOME.
import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {createInterface} from 'node:readline';
import {mkdtempSync, writeFileSync, rmSync} from 'node:fs';
import {join, resolve} from 'node:path';
import {tmpdir} from 'node:os';
assert.ok(process.env.VIS_HOME, 'Set VIS_HOME to a test installation');
const cwd=mkdtempSync(join(tmpdir(),'js worker '));
writeFileSync(join(cwd,'package.json'),'{}');
const child=spawn('vis-agent',['mcp','serve','--db',resolve(process.env.VIS_HOME,'probe.db')],{cwd,stdio:['pipe','pipe','inherit']});
const lines=createInterface({input:child.stdout})[Symbol.asyncIterator]();
const send=v=>child.stdin.write(JSON.stringify({jsonrpc:'2.0',...v})+'\n');
let next=0;
async function call(method,params={}){
 const id=++next;send({id,method,params});
 for(;;){const line=await lines.next();assert.ok(!line.done,'MCP disconnected');const m=JSON.parse(line.value);if(m.id!==id)continue;assert.ifError(m.error);return m.result;}
}
async function run(code){
 const result=await call('tools/call',{name:'py3',arguments:{code}});
 assert.equal(result.isError,false,JSON.stringify(result));console.log(result.content[0].text);
}
const timer=setTimeout(()=>child.kill(),120000);
try{
 await call('initialize',{protocolVersion:'2025-06-18',capabilities:{},clientInfo:{name:'js-worker-test',version:'1'}});
 send({method:'notifications/initialized'});
 assert.ok((await call('tools/list')).tools.some(t=>t.name==='py3'));
 for(const runtime of process.argv.slice(2)){
 assert.ok(['node','bun'].includes(runtime));
 const sample = runtime==='bun' ? `require('bun:test').test` : `require('node:test')`;
 const fixture = n=>writeFileSync(join(cwd,'one.test.js'),`${sample}('two',()=>require('node:assert').equal(1+1,${n}));`);
 fixture(2);
 await run(`report=await js.run_tests(runtime='${runtime}')
assert report['is_passed'] and report['passed']==1,report
print('${runtime} test ms',report['duration_ms'])`);
 fixture(3);
 await run(`report=await js.run_tests(runtime='${runtime}')
assert not report['is_passed'] and report['failed']==1 and report['failures'],report
print(report['failures'][0]['test'])`);
 await run(`assert (await js.repl_start(runtime='${runtime}'))['is_running']
await js.repl_eval(code='const kept: number=40')
print('started ${runtime}')`);
 await run(`import time,statistics
assert (await js.repl_start())['is_running']
times=[]
for i in range(20):
 start=time.monotonic()
 result=await js.repl_eval(code='kept+2')
 times.append((time.monotonic()-start)*1000)
 assert result['value']=='42',result
print('median ms',statistics.median(times))
assert (await js.repl_eval(code='await new Promise(()=>{})',timeout_ms=250))['error']
assert (await js.repl_eval(code='kept'))['value']=='40'
assert (await js.repl_eval(code='while(true){}',timeout_ms=250))['error']
assert (await js.repl_eval(code='kept'))['value']=='40'
assert not (await js.repl_stop())['is_running']`);
 }
}finally{clearTimeout(timer);child.stdin.end();rmSync(cwd,{recursive:true,force:true})}
