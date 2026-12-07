const path=require('node:path'),assert=require('node:assert/strict');
const{pathToFileURL}=require('node:url');
const fs=require('node:fs'),vm=require('node:vm');
const{runCases}=require('./helpers.cjs');

async function liveCursors(){
const source=fs.readFileSync(path.join(__dirname,'../src/main/assets/webroot/live-channel.js'),'utf8').replace(/^import[^\n]+\n/,'');
 const stub='export const watches=[];const spawn=(_,args)=>{watches.push(args);return{stdout:{on(){}},on(){}}},exec=async()=>{};';
 const {LiveChannel,BATTERY_INFO_WATCH_MODE,DETAIL_WATCH_MODE,watches}=await import('data:text/javascript;base64,'+Buffer.from(stub+source).toString('base64'));
 const channel=new LiveChannel();
 const packet=(id,extra={})=>({ok:true,status:{session:id,settings:{hidePct:30}},...extra});
 const batteryPanelChannel=new LiveChannel();batteryPanelChannel.setMode(BATTERY_INFO_WATCH_MODE);
 batteryPanelChannel.accept(packet(107,{batteryInfo:{cutoffMv:3050}}));
 let firstReading;
 const entry=batteryPanelChannel.live([0,0,0,0],true).then(reading=>firstReading=reading);
 await new Promise(setImmediate);
 const receivedStale=firstReading!==undefined;
 batteryPanelChannel.accept(packet(107,{batteryInfo:{cutoffMv:3100}}));
 await entry;batteryPanelChannel.close();
 assert.equal(receivedStale,false,'entering battery info waits for a fresh packet');
 assert.equal(firstReading.batteryInfo.cutoffMv,3100);
 channel.accept(packet(107,{record:{id:107},points:[[3600000,1000]]}));
 assert.equal(channel.resumeAfter,3600000);
 channel.setMode(1);channel.accept(packet(107,{batteryInfo:{cutoffMv:3050}}));
 assert.equal(channel.resumeAfter,3600000); // Same-record metadata preserves its cursor.
 channel.accept(packet(108,{batteryInfo:{cutoffMv:3050}}));
  assert.equal(channel.resumeId,108);assert.equal(channel.resumeAfter,-1);
 channel.setMode(0);channel.accept(packet(108,{record:{id:108},points:[[2000,999]]}));
 assert.equal(channel.resumeAfter,2000);
 channel.accept(packet(108));assert.equal(channel.resumeAfter,2000);
 channel.setMode(1);channel.accept(packet(109,{batteryInfo:{cutoffMv:3050}}));
  assert.equal(channel.resumeAfter,-1);
 channel.accept(packet(108));assert.equal(channel.resumeAfter,2000); // Reuse only this ID's cached cursor.
  channel.accept(packet(-1));assert.equal(channel.resumeId,0);assert.equal(channel.resumeAfter,-1);
 channel.accept(packet(-1,{records:[{id:21},{id:20}],total:60,totalRecords:80,listSmall:0}));
 assert.equal(channel.cachedList(false).total,60);assert.equal(channel.cachedList(false).totalRecords,80);assert.equal(channel.cachedList(true),null,'other visibility mode must not preload another page');
 channel.appendList(false,{records:[{id:19},{id:18}],total:60,totalRecords:80});
 channel.accept(packet(-1,{records:[{id:21},{id:20}],total:60,totalRecords:80,listSmall:0}));assert.equal(channel.cachedList(false).records.length,4,'streamed head preserves explicitly loaded pages');
 const normal={id:5,active:1,fast_seconds:0},game={id:4,active:1,fast_seconds:3};
 channel.accept(packet(4,{record:game,points:[[100,1000]],activeRecord:game,parallel:{record:normal,points:[[120000,990]]},records:[game,normal,{id:21},{id:20}],total:6,totalRecords:6,listSmall:0}));
 assert.equal(channel.rows.get(5).points.at(-1)[0],120000,'parallel ordinary data is merged into its own cursor');
 assert.deepEqual(channel.cachedList(false).records.slice(0,2).map(row=>row.id),[4,5]);
 channel.appendList(false,{records:[{id:19},{id:18}],total:6,totalRecords:6});assert.deepEqual(channel.cachedList(false).records.map(row=>row.id),[4,5,21,20,19,18],'pagination keeps game before concurrent ordinary record regardless of ID');
 channel.accept(packet(4,{record:game,parallelPrevious:{record:{...normal,active:0},points:[[121000,989]]},parallel:{record:{id:6,active:1,fast_seconds:0},points:[[0,989]]}}));
 assert.equal(channel.rows.get(5).record.active,0,'power-state changes close only the old ordinary stream');assert.equal(channel.rows.get(4).record.active,1);assert.equal(channel.rows.get(6).record.active,1);
 const detail=new LiveChannel();
 detail.accept(packet(4,{activeRecord:game,parallel:{record:normal,points:[[160000,970]]}}));
 detail.setMode(DETAIL_WATCH_MODE);detail.seedRecord(5,119000);
 let requested=detail.live([5,119000,0,0]);
 assert.deepEqual(watches.at(-1),['watch','5','119000','0','1','0','0','1'],'the watch targets the open ordinary record');
 detail.accept(packet(4,{activeRecord:game,record:normal,points:[[120000,990]],nextAfter:null}));
 assert.deepEqual((await requested).points,[[120000,990]],'an earlier tail-only cache cannot skip samples');
 detail.close();
 requested=detail.live([5,120000,0,0]);
 assert.deepEqual(watches.at(-1).slice(1,3),['5','120000'],'reconnect uses the detail cursor while the game remains active');
 const ended={...normal,active:0};
 detail.accept(packet(4,{activeRecord:game,record:ended,points:[[121000,989],[122000,988]],nextAfter:122000}));
 const page=await requested;assert.deepEqual(page.points,[[121000,989],[122000,988]]);assert.equal(page.nextAfter,122000);
 requested=detail.live([5,page.nextAfter,0,0]);
 detail.accept(packet(4,{activeRecord:game,record:ended,points:[[123000,987]],nextAfter:null}));
 const last=await requested;assert.deepEqual(last.points,[[123000,987]]);assert.equal(last.record.active,0);assert.equal(last.nextAfter,null);
 requested=detail.live([5,123000,0,0]);
 detail.accept(packet(4,{activeRecord:game,record:normal,points:Array.from({length:24001},(_,i)=>[124000+i,987]),nextAfter:null}));
 assert.equal('record' in (await requested),false,'a cache that dropped requested samples must allow a direct catch-up read');
 detail.close();
 const stats=new LiveChannel(),statsRecord={id:1,start_wall:1000,app_revision:0};
 const statsPacket=(epoch,version,apps)=>packet(1,{record:{...statsRecord},statsEpoch:epoch,statsVersion:version,apps,points:[]});
 stats.accept(statsPacket('first',0,[]));
 stats.settle(statsRecord,{apps:[{pkg:'ready'}],drainSummary:[],statsVersion:1,statsEpoch:'first',appRevision:1,usagePending:false});
 stats.accept(statsPacket('first',0,[]));assert.equal(stats.rows.get(1).apps[0].pkg,'ready','queued empty watch totals cannot overwrite completed settlement');assert.equal(stats.rows.get(1).record.app_revision,1);
 stats.accept(statsPacket('first',1,[{pkg:'ready'}]));assert.equal(stats.rows.get(1).apps[0].pkg,'ready');
 stats.accept(statsPacket('restarted',0,[{pkg:'new-process'}]));assert.equal(stats.rows.get(1).apps[0].pkg,'new-process','recorder restarts can reset the in-memory version counter');
 stats.settle({...statsRecord,start_wall:2000},{apps:[],statsVersion:5,statsEpoch:'restarted'});assert.equal(stats.rows.get(1).apps[0].pkg,'new-process','another record generation cannot publish totals');
}

async function recordLists(){
 const root=path.join(__dirname,'../src/main/assets/webroot/');
 const dom=require('./helpers.cjs').recordDom();globalThis.document=dom.document;globalThis.window={};
 globalThis.history={state:{page:'records'},pushState(state){this.state=state},replaceState(state){this.state=state},go(){},back(){}};globalThis.location={href:'https://aco.local/webroot/index.html'};
 const storage=new Map();Object.defineProperty(globalThis,'localStorage',{configurable:true,value:{getItem:key=>storage.get(key)??null,setItem:(key,value)=>storage.set(key,value)}});
 const{createRecords}=await import(pathToFileURL(path.join(root,'records.js')).href);
 const{LiveChannel}=await import(pathToFileURL(path.join(root,'live-channel.js')).href);
 const{saveFavorites}=await import(pathToFileURL(path.join(root,'preferences.js')).href);
 const channel=new LiveChannel(),calls=[],deleted=[],opened=[];let database=[],version=1,delayGame=null,tab='home';
 dom.get('showSmall').checked=false;
 const ui=createRecords({liveChannel:channel,toast:message=>{if(message!=='记录已删除')throw Error(message)},getSettings:()=>({hidePct:30}),getStatus:()=>({recordingEnabled:true}),getDetail:()=>null,getTab:()=>tab,
  openRecord:(id,record)=>opened.push([id,record]),onKindChange(){},pauseRemaining(){},onDialogClose(){},onDeleted:id=>deleted.push(id),onRefresh(){},
  api:async(action,...args)=>{
   if(action==='delete'){database=database.filter(r=>r.id!==args[0]);return{listVersion:++version};}
   calls.push(args);const[all,before,year,month,type,expected,rank,ids]=args;if(type===3&&delayGame)return delayGame;
   if(expected&&expected!==version)return{listChanged:true,listVersion:version};
   const favoriteIds=ids?.split(',').map(Number);
   const filtered=database.filter(r=>(all||r.active||r.fast_seconds>0||r.delta>30)&&(!year||r.year===year&&r.month===month)&&(!type||(type===1?r.kind==='charge':type===2?r.kind==='discharge'&&!r.fast_seconds:r.kind==='discharge'&&r.fast_seconds>0))&&(!favoriteIds||favoriteIds.includes(r.id)));
   const cursorRank=r=>r.active?(r.fast_seconds>0?0:1):2;
   const rows=before?filtered.filter(r=>cursorRank(r)>rank||cursorRank(r)===rank&&r.id<before):filtered;
   return{records:rows.slice(0,30),total:filtered.length,totalRecords:database.length,listVersion:version};
  }});
 ui.bind();
 const flush=()=>new Promise(setImmediate),record=(id,kind,fast=0,month=10)=>({id,kind,fast_seconds:fast,delta:50,active:0,year:2026,month,start_wall:1000,start_elapsed:0,end_elapsed:120000,pct_start:80,pct_end:40,rm_start:5000,rm_end:2500});
 database=[...Array.from({length:101},(_,i)=>record(200-i,'charge')),record(1,'discharge',10)];
 database[100].delta=10;
 const active={...database[0],active:1};await ui.receive({activeRecord:active},ui.pollRequest());
 assert.equal(calls.length,0,'home telemetry does not request history');assert.equal(ui.find(active.id),active);
 ui.preload();ui.preload();await flush();
 assert.equal(calls.length,1,'startup loads the default first page once while records are hidden');
 assert.equal(dom.get('records').children.length,30,'record cards are prepared before the tab opens');
 tab='records';ui.open();await flush();assert.equal(ui.snapshot().records.length,30);assert.equal(ui.snapshot().totalRecords,102);
 assert.equal(calls.length,1,'opening records uses the preloaded page');
 assert.equal(dom.get('recordCount').textContent,'101/共102条','hidden rows remain in the total across all pages');
 dom.get('showSmall').checked=true;dom.get('showSmall').onchange();await flush();
 assert.equal(dom.get('recordCount').textContent,'102/共102条','showing small records changes only the filtered count');
 dom.get('showSmall').checked=false;dom.get('showSmall').onchange();await flush();
 ui.selectKind('game');await flush();assert.deepEqual(ui.snapshot().records.map(r=>r.id),[1]);assert.equal(ui.snapshot().total,1);assert.equal(ui.snapshot().totalRecords,database.length);assert.equal(calls.at(-1)[4],3);
 assert.equal(dom.get('recordCount').textContent,'1/共102条','the selected type changes only the filtered count');
 ui.selectMonth(2026,10);await flush();database.unshift(record(201,'discharge',10));
 await ui.receive({records:[],activeRecord:null},ui.pollRequest());assert.deepEqual(ui.snapshot().records.map(r=>r.id),[201,1]);assert.equal(dom.get('recordCount').textContent,'2/共103条','live month queries refresh both counts');
 database=database.filter(r=>r.id!==1);version++;await ui.receive({records:[]},ui.pollRequest());assert.deepEqual(ui.snapshot().records.map(r=>r.id),[201],'automatic deletion removes stale filtered rows');
 ui.cancelMonth();await flush();assert.equal(ui.kind,'game');assert.equal(calls.at(-1)[2],0);
 database=Array.from({length:205},(_,i)=>record(500-i,'discharge',10));version++;ui.selectKind('game');await flush();assert.equal(ui.snapshot().records.length,30);
 await ui.more();assert.equal(ui.snapshot().records.length,60);await ui.receive({records:[]},ui.pollRequest());assert.equal(ui.snapshot().records.length,60,'head refresh retains loaded pages');assert.equal(new Set(ui.snapshot().records.map(r=>r.id)).size,60);
 let release;delayGame=new Promise(resolve=>release=resolve);const pending=ui.receive({records:[]},ui.pollRequest());
 database=[record(900,'charge')];ui.selectKind('charge');await flush();release({records:[record(1,'discharge',10)],total:1,listVersion:version});await pending;delayGame=null;
 assert.deepEqual(ui.snapshot().records.map(r=>r.id),[900],'old requests cannot overwrite a new filter');
 const card=dom.get('records').children[0];await card.click();assert.deepEqual(opened,[[900,database[0]]]);
 const remove=card.querySelector('.record-delete');await remove.click();assert.equal(dom.get('confirm').open,true);await dom.get('confirmDelete').click();
 assert.deepEqual(deleted,[900]);assert.equal(ui.snapshot().totalRecords,0);assert.equal(dom.get('confirm').open,false);
 assert.equal(dom.get('recordCount').textContent,'0/共0条');
 const historyRows=Array.from({length:100},(_,i)=>record(100-i,'charge'));
 database=[{...record(101,'discharge'),active:1},...historyRows];version++;
 ui.selectKind('all');await flush();
 assert.equal(ui.snapshot().records.at(-1).id,72);
 database=historyRows;version++;
 await ui.more();
 assert.deepEqual(calls.at(-2).slice(1),[72,0,0,0,version-1,2],'page request uses the stable sort position and revision');
 assert.equal(calls.at(-1)[1],0,'changed ordering must refresh the head before appending');
 assert.equal(ui.snapshot().records.some(r=>r.id===101),false);
 assert.equal(ui.snapshot().records.at(-1).id,71,'the record displaced by an auto-deleted active row stays visible');
 await ui.more();assert.equal(ui.snapshot().records.at(-1).id,41);
 assert.equal(ui.snapshot().records.length,60);
 database=[record(302,'charge',0,11),{...record(301,'charge'),delta:10},...historyRows];version++;
 saveFavorites(new Set([...historyRows.slice(-40).map(row=>row.id),...Array.from({length:165},(_,i)=>i+101),301,302]));
 await dom.get('filterFavorite').click();await flush();
 assert.equal(dom.get('recordCount').textContent,'41/共102条','favorites count all matching records across batches, including rows beyond the first page');
 assert.equal(ui.snapshot().records[0].id,302,'favorite batches are merged in record order');
 assert.equal(ui.snapshot().records.length,30);
 await ui.more();assert.equal(ui.snapshot().records.length,41);
 ui.selectMonth(2026,10);await flush();
 assert.equal(dom.get('recordCount').textContent,'40/共102条','month and small-record filters also apply to favorites');
 dom.get('showSmall').checked=true;dom.get('showSmall').onchange();await flush();
 assert.equal(dom.get('recordCount').textContent,'41/共102条');
 ui.selectKind('game');await flush();assert.equal(dom.get('recordCount').textContent,'0/共102条');
}

async function recordDisplay(){
const root=path.join(__dirname,'../src/main/assets/webroot/');
const{recordChanges,recordIsLive,recordEndWall}=await import(pathToFileURL(path.join(root,'record-display.js')).href);
const{canEstimateRemaining}=await import(pathToFileURL(path.join(root,'estimate.js')).href);
const status={session:20,normalSession:10,gameSession:20};
const started=Date.UTC(2026,11,31,23,50),ended={active:0,start_wall:started,start_elapsed:1000,end_elapsed:1801000};
assert.equal(recordEndWall(ended),Date.UTC(2027,0,1,0,20));
assert.equal(recordEndWall({...ended,active:1}),null);
assert.equal(recordEndWall({...ended,end_elapsed:999}),null);
assert.equal(recordEndWall({...ended,start_wall:null}),null);
assert.equal(recordEndWall({...ended,end_elapsed:1000}),started);
const adjustedWall=started-3600000;
assert.equal(recordEndWall({...ended,end_wall:adjustedWall}),adjustedWall,'the last recorded sample wins after a clock adjustment');
assert.equal(recordEndWall({...ended,active:1,end_wall:adjustedWall}),null,'the record has not ended yet');
assert.ok(recordIsLive({id:10,active:1},status));assert.ok(recordIsLive({id:20,active:1},status));assert.ok(!recordIsLive({id:20,active:0},status));assert.ok(!recordIsLive({id:30,active:1},status));
assert.equal(canEstimateRemaining({fast_seconds:3},{online:true,onlineKnown:true}),false);
assert.equal(canEstimateRemaining({fast_seconds:3},{online:null,onlineKnown:false}),false);
assert.equal(canEstimateRemaining({fast_seconds:3},{online:false,onlineKnown:true}),true);
assert.equal(canEstimateRemaining({fast_seconds:0},{online:true,onlineKnown:true}),true);
const record={kind:'discharge',pct_start:81,pct_end:77,rm_start:5100,rm_end:4800};
  const changes=recordChanges(record);
  assert.deepEqual(changes.primary,{text:'−4%',flow:'discharge'});
  assert.deepEqual(changes.secondary,{text:'−300',flow:'discharge'});
  const charge=recordChanges({...record,kind:'charge',pct_start:40,pct_end:80,rm_start:2500,rm_end:5000});
  assert.deepEqual(charge.primary,{text:'+40%',flow:'charge'});
  assert.deepEqual(charge.secondary,{text:'+2,500',flow:'charge'});
  const game={...record,fast_seconds:3,pct_start:40,pct_end:60,rm_start:2500,rm_end:3500};
  assert.equal(recordChanges(game).primary.flow,'charge');assert.equal(recordChanges(game).secondary.flow,'charge');
  assert.equal(recordChanges({...game,pct_end:30,rm_end:2000}).primary.flow,'discharge');assert.equal(recordChanges({...game,rm_end:2000}).secondary.flow,'discharge');
  const unchanged=recordChanges({...game,pct_end:40,rm_end:2500});assert.deepEqual(unchanged.primary,{text:'+0%',flow:''});assert.deepEqual(unchanged.secondary,{text:'+0',flow:''});
}

async function detailPaging(){
 globalThis.window={};
 const{readRecordDetail}=await import(pathToFileURL(path.join(__dirname,'../src/main/assets/webroot/record-detail.js')).href);
 const calls=[],record={id:9,start_elapsed:10,end_elapsed:310};
 const api=async(...args)=>{calls.push(args);return calls.length===1?{record,points:[[0]],nextAfter:100,apps:[]}:{record,points:[[200]],nextAfter:null};};
 const data=await readRecordDetail(api,9,0,1000,1600);assert.deepEqual(data.points,[[0],[200]]);assert.equal(calls[1][3],300,'later pages stay within the opened record endpoint');
 let canceled=false,count=0;
 const stale=await readRecordDetail(async()=>{count++;canceled=true;return{record,points:[[0]],nextAfter:100}},9,0,1000,1600,()=>canceled);
 assert.equal(stale,null);assert.equal(count,1,'leaving the page prevents additional detail pages');

 const{prepareRecordDetail,fullRecordEnd,previewBudget}=await import(pathToFileURL(path.join(__dirname,'../src/main/assets/webroot/record-detail-data.js')).href);
 const requests=[];
 const discharge={...record,kind:'discharge',fast_seconds:0};
 let sendFirst,sendUsage,sendSpans;
 const foreground=(action,...args)=>{
   requests.push([action,...args]);
   if(action==='settle_usage')return new Promise(resolve=>{sendUsage=resolve;});
   if(action==='screen_off_spans')return new Promise(resolve=>{sendSpans=resolve;});
   if(args.length===5)return Promise.resolve({points:[[200]],nextAfter:null});
   return new Promise(resolve=>{sendFirst=resolve;});
 };
 const prepared=prepareRecordDetail(foreground,9,discharge);
 assert.deepEqual(requests.map(row=>row[0]),['detail_curve','settle_usage','screen_off_spans']);
 let shown;
 const curve=readRecordDetail(foreground,9,0,fullRecordEnd,previewBudget,()=>false,prepared.curve,r=>{shown=r;});
 sendFirst({record:discharge,points:[[0]],nextAfter:100});
 const opened=await curve;
 assert.equal(shown,discharge);
 assert.deepEqual(opened.points,[[0],[200]],'slow auxiliary data must not block the curve');
 assert.deepEqual(requests.at(-1),['detail_curve',9,0,300,previewBudget,100]);
 sendUsage({apps:[]});sendSpans({spans:[]});
 await Promise.all([prepared.usage,prepared.screenOff]);

 const gameRequests=[];
 const game=prepareRecordDetail(async(action)=>{gameRequests.push(action);return{};},9,{...discharge,fast_seconds:3});
 assert.deepEqual(gameRequests,['detail_curve','settle_usage','performance']);
 await game.performance;
}

async function pausedDetailEnding(){
 const root=pathToFileURL(path.join(__dirname,'../src/main/assets/webroot/')).href;
 const{createRecordDetail}=await import(root+'record-detail.js');
 const{Chart}=await import(root+'chart.js');
 const{stamp,reasons}=await import(root+'record-display.js');
 const{document,get}=require('./helpers.cjs').recordDom();
 document.documentElement=get('html');
 Object.assign(globalThis,{document,window:{addEventListener(){}},history:{state:{page:'record',id:9}},ResizeObserver:class{observe(){}}});
 const heading=document.createElement('header');heading.className='record-detail-head';get('detailScroll').append(heading);
 Object.assign(get('plot'),{getContext:()=>({}),after(){}});
 const draw=Chart.prototype.draw;Chart.prototype.draw=()=>{};
 try{
  const start=Date.UTC(2026,10,15,13),record={id:9,kind:'charge',active:1,start_wall:start,start_elapsed:0,end_elapsed:1000};
  const ui=createRecordDetail({api:async action=>action==='charge_integral'?{mah:null}:{record,points:[[0]]},liveChannel:{seedRecord(){},setMode(){}},toast:assert.fail,beforeOpen(){},onShow(){},onRefresh(){}});
  ui.bind();await ui.open(9,record);assert.equal(heading.dataset.active,'1');
  get('followLatest').click();assert.match(get('chartInfo').textContent,/已暂停跟随/);
  const endWall=start-3600000;
  await ui.receive({record:{...record,active:0,reason:'unplugged',end_wall:endWall},points:[]},ui.pollRequest());
  assert.equal(get('detailState').textContent,reasons.unplugged);assert.equal(heading.dataset.active,'0');
  assert.equal(get('detailEnd').textContent,stamp(endWall));assert.equal(get('detailEnd').dateTime,new Date(endWall).toISOString());
  assert.equal(get('followLatest').hidden,true);await ui.close();
 }finally{Chart.prototype.draw=draw;}
}

async function usageCompletion(){
 const{RecordUsageRefresh}=await import(pathToFileURL(path.join(__dirname,'../src/main/assets/webroot/record-usage-refresh.js')).href);
 let now=0,serial=0,shown=true,record={id:7,start_wall:1000,kind:'discharge',active:0,app_revision:0},calls=0,read;
 const timers=new Map(),updates=[];
 const options={now:()=>now,setTimer:(fn,delay)=>{const id=++serial;timers.set(id,{fn,at:now+delay});return id},clearTimer:id=>timers.delete(id)};
 let refresh;
 const pending=()=>({record:{...record},apps:[],statsVersion:0,usagePending:true});
 const complete=()=>({apps:[{pkg:'app',energyMwh:50}],drainSummary:[],statsVersion:1,appRevision:0,usagePending:false});
 const apply=(result,id)=>{updates.push({id,...result});refresh.update({record:{...record},...result});};
 refresh=new RecordUsageRefresh(async(action,id)=>{assert.equal(action,'settle_usage');calls++;return read(id);},()=>record,()=>shown,apply,options);
 const advance=async ms=>{now+=ms;for(const[id,task]of [...timers])if(task.at<=now){timers.delete(id);task.fn();}for(let i=0;i<12;i++)await Promise.resolve();};
 read=async()=>calls===1?{...complete(),apps:[],statsVersion:0,usagePending:true}:complete();
 refresh.update(pending());refresh.update(pending());assert.equal(timers.size,1,'re-rendering does not duplicate or delay settlement');
 await advance(500);assert.equal(calls,1);assert.equal(updates[0].usagePending,true);
 await advance(2999);assert.equal(calls,1);await advance(1);assert.equal(calls,2);assert.equal(updates.at(-1).apps[0].pkg,'app');
 await advance(60000);assert.equal(calls,2,'ended record completes without any new curve points and stops retrying');
 refresh.close();timers.clear();calls=0;updates.length=0;read=async()=>{if(calls===1)throw Error('temporary event read failure');return complete();};
 refresh.update(pending());await advance(500);assert.equal(calls,1);assert.equal(updates.length,0);
 shown=false;refresh.pause();await advance(60000);assert.equal(calls,1,'background pages do not settle');
 shown=true;refresh.resume();await advance(0);assert.equal(calls,2);assert.equal(updates.length,1,'resume retries after transient failure');
 refresh.close();timers.clear();calls=0;updates.length=0;let release;
 read=async()=>new Promise(resolve=>release=resolve);refresh.update(pending());await advance(500);assert.equal(calls,1);
 record={...record,id:8,start_wall:2000};refresh.update(pending());release(complete());await advance(0);assert.equal(updates.length,0,'previous record completion cannot overwrite another record');
 read=async()=>complete();await advance(500);assert.equal(updates.at(-1).id,8);
 refresh.close();timers.clear();calls=0;updates.length=0;
 read=async()=>new Promise(resolve=>release=resolve);refresh.update(pending());await advance(500);
 refresh.update({record,apps:[{pkg:'newer'}],statsVersion:2,usagePending:false});release(complete());await advance(0);
 assert.equal(updates.length,0,'in-flight settlement cannot replace a newer displayed result');
 refresh.close();refresh.update({record,apps:[],statsVersion:2,usagePending:false});await advance(60000);assert.equal(calls,1,'confirmed empty results do not repeatedly recalculate');
 refresh.close();timers.clear();calls=0;updates.length=0;read=async()=>new Promise(resolve=>release=resolve);
 refresh.update(pending());await advance(500);shown=false;refresh.pause();release(complete());await advance(0);assert.equal(updates.length,0,'completion while hidden does not repaint or keep polling');assert.equal(timers.size,0);
 shown=true;read=async()=>complete();refresh.resume();await advance(3000);assert.equal(updates.length,1,'pending result resumes automatically on returning to the page');
 refresh.close();
 // Browser timer APIs reject an arbitrary object receiver. Exercise defaults,
 // rather than only the injected clock used by the retry timing cases above.
 const originalSet=globalThis.setTimeout,originalClear=globalThis.clearTimeout,pendingTimers=new Map();let handle=0,defaultApplied=false;
 try{
  globalThis.setTimeout=function(callback){if(this!==undefined&&this!==globalThis)throw TypeError('Illegal invocation');pendingTimers.set(++handle,callback);return handle;};
  globalThis.clearTimeout=function(id){if(this!==undefined&&this!==globalThis)throw TypeError('Illegal invocation');pendingTimers.delete(id);};
  const native=new RecordUsageRefresh(async()=>complete(),()=>record,()=>true,result=>{defaultApplied=true;native.update({record,...result});});
  native.update(pending());native.pause();assert.equal(pendingTimers.size,0);native.resume();assert.equal(pendingTimers.size,1);
  [...pendingTimers.values()][0]();for(let i=0;i<8;i++)await Promise.resolve();assert.equal(defaultApplied,true,'default timers support the browser receiver contract');native.close();
 }finally{globalThis.setTimeout=originalSet;globalThis.clearTimeout=originalClear;}
}

runCases([liveCursors,recordLists,recordDisplay,detailPaging,pausedDetailEnding,usageCompletion]).then(()=>console.log('Records: pagination, filters, deletion, live cursors, detail paging, ending while paused and deferred usage completion passed')).catch(error=>{console.error(error);process.exitCode=1;});
