const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const script = fs.readFileSync(__dirname+'/../src/main/assets/import-v3.js','utf8');

async function run(inputs, prefs, failure, cleanupCount) {
  const log = [], chunks = [], parts = [];
  let finished, problem, buffer = '';
  const FrontImport = {
    part(text, last) {
      assert(text.length <= 49152);
      assert(!/[\uD800-\uDBFF]$/.test(text));
      parts.push([text,last]); chunks.push(text.length); buffer += text;
      if (last) { log.push(...JSON.parse(buffer)); buffer = ''; }
      return failure !== 'cancel';
    },
    finish(total) { finished=total; },
    fail(error) { problem=error; }
  };
  const indexedDB = {
    async databases() {return Object.keys(inputs).map(name=>({name}));},
    deleteDatabase(name) {
      const req={};
      queueMicrotask(()=>{
        if(failure==='delete'&&name==='acol.charge-integral.cache'){req.onerror();return;}
        delete inputs[name];req.onsuccess();
      });
      return req;
    },
    open(name) {
      const req={};
      queueMicrotask(()=>{
        if(!(name in inputs)){
          req.transaction={abort(){queueMicrotask(()=>req.onerror())}};
          req.onupgradeneeded();return;
        }
        if(failure==='blocked'){req.onblocked();return;}
        req.result={
          close(){},
          objectStoreNames:Object.assign(Object.keys(inputs[name]),{contains:s=>s in inputs[name]}),
          transaction(store, mode) {
            assert.equal(mode,'readonly');
            const values=inputs[name][store];
            const tx={abort(){tx.onabort()},objectStore(){return{
              count:()=>{
                if(cleanupCount!==undefined)queueMicrotask(()=>tx.oncomplete());
                return {result:values.length+Number(failure==='count')};
              },
              openCursor(){
                const r={};let index=0;
                function next(){
                  if(index===values.length){r.result=null;r.onsuccess();tx.oncomplete();return;}
                  r.result={value:values[index++],continue(){queueMicrotask(next)}};
                  r.onsuccess();
                }
                queueMicrotask(next);return r;
              }
            }}};
            return tx;
          }
        };req.onsuccess();
      });
      return req;
    }
  };
  if(failure==='legacy')delete indexedDB.databases;
  if(failure==='unavailable')indexedDB.databases=async()=>{throw Error('Not supported')};
  const localStorage={length:Object.keys(prefs).length,key:i=>Object.keys(prefs)[i],getItem:k=>prefs[k],setItem:(k,v)=>{prefs[k]=v},removeItem:k=>{delete prefs[k]}};
  await vm.runInNewContext(script,{FrontImport,localStorage,indexedDB,cleanupCount});
  return {log,finished,problem,chunks,parts};
}
(async()=>{
  const prefs={'battery_curves.favorites.v1':'[23,25]','acol.theme.preference':'{"dark":true}','acol.performance.selection':'["fps"]','unrelated':'ignore'};
  const inputs={'acol.daily-usage.cache':{summaries:[{deleted:true}],days:[{zone:'Asia/Shanghai'}],day_apps:[{apps:Array(8000).fill('历史数据')}] }};
  for (const name of ['charge-integral','interval-app','record-energy','screen-time'])
    inputs['acol.'+name+'.cache']={records:[{key:'23:10',recordId:23}]};
  const original=JSON.stringify(inputs);
  const {log,finished,problem,chunks}=await run(inputs,prefs);
  assert.equal(problem,undefined);assert.equal(finished,10);assert.equal(finished,log.length);
  assert.equal(log[3][0],'summaries');assert.equal(log[5][0],'days');
  assert.equal(log[4][1].apps.length,8000);assert(chunks.length>1);
  assert.equal(JSON.stringify(inputs),original);
  assert.equal((await run({},{})).finished,0);
  for (const why of ['count','blocked','cancel']) {
    const failed=await run(inputs,prefs,why);
    assert(failed.problem);assert.equal(failed.finished,undefined);
  }
  for(const mode of ['legacy','unavailable']){
    const result=await run({'acol.screen-time.cache':inputs['acol.screen-time.cache']},prefs,mode);
    assert.equal(result.finished,4);assert.equal(result.problem,undefined);
  }
  const zone='Asia/Shanghai',dayStart=Date.parse('2025-12-31T00:00:00+08:00');
  const meta={zone,dayStart,through:dayStart+86400000};
  const app={pkg:'example',label:'示例',ms:600000};
  const hours=Array.from({length:24},(_,h)=>({onMs:h===6?600000:0,coveredMs:3600000}));
  inputs['acol.daily-usage.cache']={
    summaries:[{...meta,coveredMs:86400000,onMs:600000},{zone,dayStart:dayStart-86400000,through:dayStart,deleted:true,coveredMs:0}],
    hours:[{...meta,hours}],day_apps:[{...meta,apps:[app]}],
    hour_apps:[{...meta,hour:6,apps:[app]}],app_totals:[{...meta,...app}],
    app_hours:[{...meta,...app,ms:hours.map(h=>h.onMs)}],
    progress:[{...meta,state:'seed'}],
    days:[{...meta,hours:[]},{...meta,dayStart:dayStart-86400000,hours:[]}],
    month_apps:[{}],app_total_days:[{}]
  };
  const prefix=JSON.stringify([['prefs',{key:'acol.boundary',value:''}]]).indexOf('"value":"')+9;
  const sample=await run(inputs,{'acol.boundary':'x'.repeat(49151-prefix)+'😀',...prefs});
  assert.equal(sample.problem,undefined);
  assert.equal(sample.chunks[0],49151);
  assert.equal(sample.finished,18);
  if(process.argv[2]==='--fixture')fs.writeFileSync(process.argv[3],JSON.stringify({parts:sample.parts,finished:sample.finished}));
  const copy=structuredClone(inputs),old={...prefs};
  copy.unrelated={items:[1]};
  const expected=(await run(copy,old)).finished;
  const snapshot=JSON.stringify(copy);
  assert((await run(copy,old,null,expected+1)).problem);
  assert.equal(JSON.stringify(copy),snapshot);
  copy['acol.daily-usage.cache'].unknown=[];
  assert((await run(copy,old,null,expected)).problem);
  delete copy['acol.daily-usage.cache'].unknown;
  assert.equal(JSON.stringify(copy),snapshot);
  assert((await run(copy,old,'delete',expected)).problem);
  assert.equal(copy['acol.daily-usage.cache'],undefined);
  assert(old['battery_curves.favorites.v1']);
  assert.equal((await run(copy,old,null,expected)).finished,expected);
  assert.deepEqual(old,{unrelated:'ignore'});
  assert.deepEqual(copy,{unrelated:{items:[1]}});
  assert.equal((await run(copy,old,null,expected)).finished,expected);
  console.log('Legacy cleanup: scope, count mismatch, interruption and resume passed');
  console.log('Front import: five databases, preferences, bounded batches, abort and count validation passed');
})().catch(e=>{console.error(e);process.exitCode=1});
