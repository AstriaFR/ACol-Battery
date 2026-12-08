const path=require('node:path'),assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm');
const{mock}=require('node:test');
const{pathToFileURL}=require('node:url');
const{recordDom,runCases}=require('./helpers.cjs');

const webroot=path.join(__dirname,'../src/main/assets/webroot');
const url=name=>pathToFileURL(path.join(webroot,name)).href;

async function startupProgress(){
  const source=fs.readFileSync(path.join(webroot,'app.js'),'utf8'),html=fs.readFileSync(path.join(webroot,'index.html'),'utf8');
  const events=new Map(),warning={dataset:{},textContent:html.match(/<p id="warning"[^>]*>([^<]*)<\/p>/)[1]};let status='';
  assert.equal(warning.textContent,'','the initial HTML must not reserve space for connection status');
  const initial={ok:true,recorderReady:true,frameworkHealthy:true,reading:{pct:67}};
  let pendingInitial=initial,reads=0;
  const window={AcoNative:{connectionStatus:()=>status,takeInitialStatus:()=>{
    reads++;const value=pendingInitial;pendingInitial=null;return JSON.stringify(value);
  }},addEventListener:(event,handler)=>events.set(event,handler)};
  const rendered=[],dom=recordDom();
  const context={window,$:id=>id==='warning'?warning:dom.get(id),document:{hidden:false},
    history:{state:{page:'home'}},lastStatus:null,liveChannel:{latest:null},renderStatus:value=>rendered.push(value.reading.pct)};
  vm.createContext(context);
  vm.runInContext(source.slice(source.indexOf('function connectionMessage('),source.indexOf('let uiSettings=')),context);
  assert.equal(warning.textContent,'');
  status='连接失败';events.get('aco-connection')({detail:status});assert.equal(warning.textContent,status);
  assert.equal(context.connectionMessage('连接超时'),status,'a connection failure must remain visible');
  warning.dataset.startupError='1';warning.textContent='页面启动失败';events.get('aco-connection')({detail:''});assert.equal(warning.textContent,'页面启动失败');
  delete warning.dataset.startupError;status='';assert.equal(context.connectionMessage('连接超时'),'连接超时');
  events.get('aco-connection')({detail:''});assert.equal(reads,0,'startup must wait for page setup');
  window.__acoPageReady=true;
  dom.get('homePage').hidden=false;dom.get('appShell').hidden=false;
  context.renderInitialStatus();assert.deepEqual(rendered,[67]);
  context.lastStatus=null;pendingInitial=initial;
  context.liveChannel.latest={status:{reading:{pct:68}}};
  events.get('aco-connection')({detail:''});
  assert.equal(reads,1,'handshake data cannot replace a received live packet');
  context.liveChannel.latest=null;context.history.state.page='settings';
  events.get('aco-connection')({detail:''});assert.equal(reads,1,'handoff must leave other pages alone');
  context.history.state.page='home';
  events.get('aco-connection')({detail:''});assert.deepEqual(rendered,[67,67],'a late handshake can also paint the first reading');
  delete window.__acoPageReady;
  const inline=html.match(/<script>([\s\S]*?)<\/script>/)[1];
  vm.runInNewContext(inline,{window,localStorage:{getItem:()=>null},matchMedia:()=>({matches:false}),document:{documentElement:{dataset:{}},getElementById:()=>warning}});
  warning.textContent='等待 root 授权…';events.get('error')({});assert.equal(warning.dataset.startupError,'1');assert.notEqual(warning.textContent,'等待 root 授权…');
  const warningBlock=source.slice(source.indexOf('const warnings=[]'),source.indexOf("$('warning').textContent=warnings.join"));
  const warningsFor=s=>Array.from(vm.runInNewContext(`${warningBlock}\nwarnings;`,{s,r:{},recording:true}));
  const broadcast={capabilities:31,screenFallback:true,screenEventApi:'screen_broadcast',screenStateAvailable:true};
  assert.deepEqual(warningsFor(broadcast),[]);
  assert.ok(warningsFor({...broadcast,screenStateAvailable:false}).length>0,'unavailable screen state warns the user');
  assert.ok(warningsFor({...broadcast,screenEventApi:'state_poll'}).length>0,'polling fallback warns about delayed screen transitions');
}

async function requestTimeout(){
  const timers=[];globalThis.window={};globalThis.AcoNative={post(){}};
  const bridgeSource=fs.readFileSync(path.join(webroot,'root-bridge.js'),'utf8');
  const bridge=await import('data:text/javascript;base64,'+Buffer.from('const setTimeout=(fn,ms)=>{globalThis.__timers.push({fn,ms});return 1;},clearTimeout=()=>{};'+bridgeSource).toString('base64'));
  globalThis.__timers=timers;
  const pending=bridge.exec('test');
  assert.ok(timers.length===1&&timers[0].ms>0,'pending request schedules a bounded timeout');
  timers[0].fn();
  await assert.rejects(pending,/超时/);
}

async function settingsPageOpening(){
  const source=fs.readFileSync(path.join(webroot,'app.js'),'utf8'),dom=recordDom();
  const calls=[];
  let finishRead,finishModule;
  const startingPanel=new Promise(resolve=>{finishModule=resolve;});
  const firstRead=new Promise(resolve=>{finishRead=resolve;});
  const entry={id:'advancedPage',action:'oplus_votes',load(){calls.push('module');return startingPanel;}};
  const context={$:dom.get,settingsChildren:{advanced:entry},pendingPanel:null,usageNavigation:0,pollTimer:0,document:{},
    history:{state:{page:'advanced'}},batteryPanel:{close(){}},liveChannel:{close(){}},closeSettingsChildren(){},clearTimeout(){},
    closePendingPanel(){context.pendingPanel=null;},showPendingPanel(id){context.pendingPanel={root:dom.get(id)};},
    api(action){calls.push(action);return firstRead;}};
  vm.createContext(context);
  vm.runInContext(source.slice(source.indexOf('async function showSettingsChild'),source.indexOf('for(const [button,parent,page]')),context);
  const opening=context.showSettingsChild('advanced');
  assert.deepEqual(calls,['oplus_votes','module'],'data and page module start without waiting for either');
  finishModule({open(initial){assert.equal(initial,firstRead);calls.push('open');}});
  await new Promise(setImmediate);
  assert.ok(context.pendingPanel);
  assert.equal(calls.includes('open'),false);
  finishRead({nodes:{}});
  await opening;
  assert.deepEqual(calls,['oplus_votes','module','open']);
  assert.equal(context.pendingPanel,null);

  let finishLate;
  context.api=()=>new Promise(resolve=>{finishLate=resolve;});
  const leaving=context.showSettingsChild('advanced');
  context.usageNavigation++;context.history.state={page:'home'};
  context.closePendingPanel();
  finishLate({nodes:{}});
  await leaving;
  assert.deepEqual(calls,['oplus_votes','module','open'],'a late read cannot open a page the user has left');
}

async function usageIconsAfterResume(){
  const dom=recordDom(),visibility=[],requests=[];
  globalThis.document=dom.document;
  document.addEventListener=(event,listener)=>{if(event==='visibilitychange')visibility.push(listener);};
  dom.get('usageDayHint').before=()=>{};
  globalThis.window={addEventListener(){},AcoNative:{requestAppIcons(id,items){requests.push({id,items:JSON.parse(items)});}}};
  const previousObserver=Object.getOwnPropertyDescriptor(globalThis,'IntersectionObserver');
  globalThis.IntersectionObserver=class{};
  mock.timers.enable({apis:['setTimeout']});
  try{
    const{UsageDetailsPanel}=await import(url('usage-details.js'));
    const panel=new UsageDetailsPanel(null,()=>null,()=>{});
    panel.state={page:'usage-day'};
    const first=dom.get('firstIcon'),second=dom.get('secondIcon');
    first.isConnected=second.isConnected=true;
    const image='data:image/webp;base64,AA==';
    panel.paintIcon(first,'com.example.first','First');
    panel.paintIcon(second,'com.example.second','Second');
    panel.loadIcon(first,first.dataset.pkg);
    mock.timers.tick(40);
    assert.deepEqual(requests.map(request=>request.items),[['com.example.first']]);

    document.hidden=true;visibility.forEach(listener=>listener());
    panel.loadIcon(second,second.dataset.pkg);
    window.__acoAppIcons(requests[0].id,{'com.example.first':image});
    await Promise.resolve();
    mock.timers.tick(40);
    assert.equal(requests.length,1,'queued icons wait while the app is in the background');

    document.hidden=false;visibility.forEach(listener=>listener());
    mock.timers.tick(40);
    assert.equal(first.querySelector('img')?.src,image,'a response received in the background is displayed on return');
    assert.deepEqual(requests.map(request=>request.items),[['com.example.first'],['com.example.second']]);
    window.__acoAppIcons(requests[1].id,{'com.example.second':image});
    await Promise.resolve();
    assert.equal(second.querySelector('img')?.src,image,'the queued icon loads on the same page');
  }finally{
    mock.timers.reset();
    if(previousObserver)Object.defineProperty(globalThis,'IntersectionObserver',previousObserver);
    else delete globalThis.IntersectionObserver;
  }
}

async function themeAndSystemBars(){
  const storage=new Map(),listeners=new Map();let nativeDark=true;
  globalThis.localStorage={getItem:key=>storage.get(key)??null,setItem:(key,value)=>storage.set(key,value)};
  globalThis.matchMedia=()=>({matches:false,addEventListener(){}});
  globalThis.window={AcoNative:{isSystemDark:()=>nativeDark,setDarkTheme(){}},addEventListener:(key,cb)=>listeners.set(key,cb)};
  globalThis.document={documentElement:{dataset:{},style:{}},querySelector:()=>null};
  const{ThemeController}=await import(url('theme.js'));
  const controller=new ThemeController();
  assert.equal(controller.dark,true,'native system night mode overrides light WebView media query');
  nativeDark=false;listeners.get('aco-system-theme')();assert.equal(document.documentElement.dataset.theme,'light');
  controller.cycle();assert.equal(controller.preference.step,'reverse');assert.equal(controller.dark,true);
  nativeDark=true;listeners.get('aco-system-theme')();assert.equal(controller.dark,true,'manual choice remains fixed');
  controller.cycle();assert.equal(controller.preference.step,'same');assert.equal(controller.dark,true);
  controller.cycle();assert.equal(controller.preference.step,'auto');nativeDark=false;listeners.get('aco-system-theme')();assert.equal(controller.dark,false);
  delete window.AcoNative.isSystemDark;controller.media.matches=true;controller.apply();assert.equal(controller.dark,true,'browser fallback');

  localStorage.setItem('acol.theme.preference',JSON.stringify({step:'auto'}));nativeDark=false;window.AcoNative.isSystemDark=()=>nativeDark;
  const snapshots=[],presentations=[],barColors=[];window.AcoNative.setDarkTheme=dark=>barColors.push(dark);
  document.startViewTransition=commit=>{
    snapshots.push(commit);let ready;
    const promise=new Promise(resolve=>{ready=resolve;});presentations.push(ready);
    return{skipTransition(){ready();},ready:promise,finished:Promise.resolve()};
  };
  const fast=new ThemeController();assert.equal(snapshots.length,0,'startup remains synchronous');
  fast.cycle();assert.equal(snapshots.length,1);fast.apply();assert.equal(snapshots.length,1,'duplicate notifications do not queue redraws');
  fast.cycle();assert.equal(document.documentElement.dataset.theme,'light');snapshots[0]();assert.equal(document.documentElement.dataset.theme,'light','obsolete queued snapshot cannot restore dark mode');
  await Promise.resolve();assert.ok(barColors.every(dark=>!dark),'skipped stale presentation never changes system bars');
  fast.cycle();nativeDark=true;fast.apply();assert.equal(snapshots.length,2);snapshots[1]();assert.equal(document.documentElement.dataset.theme,'dark');
  assert.equal(barColors.at(-1),false,'DOM update alone must not change system bars');
  presentations[1]();await Promise.resolve();assert.equal(barColors.at(-1),true,'system bars follow the prepared new presentation');
  nativeDark=false;fast.apply();snapshots[2]();
  fast.cycle();assert.equal(snapshots.length,4);snapshots[3]();
  const before=barColors.length;nativeDark=true;fast.cycle();await Promise.resolve();
  assert.equal(barColors.length,before+1);assert.equal(barColors.at(-1),true);
  presentations[2]();presentations[3]();await Promise.resolve();assert.equal(barColors.at(-1),true,'late ready callbacks never restore an old bar color');
  delete document.startViewTransition;

  const{PerformancePanel}=await import(url('performance-panel.js'));
  const panel=Object.create(PerformancePanel.prototype),enabled=new Set(['gpuFreq']);
  const maximum=new Map([['fps',120]]),frequencyRanges=new Map([['gpuFreq',1000]]),view=[20,40];
  panel.id=1;panel.chart={metrics:[{key:'fps'},{key:'gpuFreq'}],enabled,maximum,frequencyRanges,window:view,axisKey:'gpuFreq'};
  let legends=0,renders=0;panel.legend=()=>legends++;panel.render=()=>renders++;
  document.documentElement.dataset.theme='dark';panel.refreshTheme();
  assert.equal(legends,1);assert.equal(renders,1);
  assert.equal(panel.chart.enabled,enabled);assert.equal(panel.chart.maximum,maximum);assert.equal(panel.chart.frequencyRanges,frequencyRanges);assert.equal(panel.chart.window,view);assert.equal(panel.chart.axisKey,'gpuFreq');
}

async function navigationMotion(){
  const listeners=new Map(),observers=[],animations=[];
  globalThis.window={addEventListener:(name,fn)=>{const list=listeners.get(name)||[];list.push(fn);listeners.set(name,list);}};
  const media={matches:false,addEventListener(name,fn){this.change=fn;}};globalThis.matchMedia=()=>media;
  const element=(id,hidden=true,parent=null)=>({id,hidden,parent,events:{},addEventListener(name,fn){this.events[name]=fn;},closest(){return this.hidden||this.parent?.hidden?this:null;},animate(frames,options){let reject,resolve;const animation={frames,options,cancelled:false,finished:new Promise((a,b)=>{resolve=a;reject=b;}),cancel(){this.cancelled=true;reject(Error('cancelled'));},finish(){resolve();}};animations.push({node:this,animation});return animation;}});
  const shell=element('appShell',false),home=element('homePage',false,shell),records=element('recordsPage',true,shell),settings=element('settingsPanel',true,shell),detail=element('detail'),week=element('usageWeekDetail'),dialog=element('modal',false);
  const nodes=[shell,home,records,settings,detail,week],byId=new Map(nodes.map(n=>[n.id,n]));
  globalThis.document={hidden:false,documentElement:{hasAttribute:()=>false},getElementById:id=>byId.get(id),querySelectorAll:selector=>selector==='dialog'?[dialog]:[],addEventListener:window.addEventListener};
  globalThis.history={state:{page:'home',homeDepth:0},pushState(state){this.state=state;},replaceState(state){this.state=state;}};
  globalThis.MutationObserver=class{constructor(callback){this.callback=callback;this.targets=new Map();observers.push(this);}observe(node,options){this.targets.set(node,options);}};
  const mutation=(node,attribute)=>{for(const observer of observers)if(observer.targets.get(node)?.attributeFilter.includes(attribute))observer.callback([{target:node}]);};
  const emit=(name,event)=>{for(const fn of listeners.get(name)||[])fn(event);};
  const flush=()=>new Promise(setImmediate);
  const{installPageMotion}=await import(url('page-motion.js'));installPageMotion();
  assert.equal(animations.length,0,'initial paint must not replay navigation');
  history.replaceState({page:'settings',homeDepth:1});home.hidden=true;settings.hidden=false;mutation(settings,'hidden');await flush();assert.equal(animations.length,0,'startup routing has no animation');
  history.replaceState({page:'home',homeDepth:0});settings.hidden=true;home.hidden=false;mutation(home,'hidden');await flush();
  emit('pointerdown');
  history.pushState({page:'records',homeDepth:1});home.hidden=true;records.hidden=false;mutation(records,'hidden');await flush();assert.equal(animations.at(-1).node,records);
  const first=animations.at(-1).animation;mutation(records,'hidden');await flush();assert.equal(animations.length,1,'live refresh is not navigation');
  const startX=animation=>Number(animation.frames[0].transform?.match(/^translateX\((-?[\d.]+)px\)$/)?.[1]);
  history.pushState({page:'record',homeDepth:2});shell.hidden=true;detail.hidden=false;mutation(shell,'hidden');mutation(detail,'hidden');await flush();assert.equal(first.cancelled,true,'superseded page releases its animation');assert.ok(startX(animations.at(-1).animation)>0,'forward enters from the right');
  const forward=animations.at(-1).animation;history.state={page:'records',homeDepth:1};emit('popstate',{state:history.state});detail.hidden=true;shell.hidden=false;mutation(detail,'hidden');mutation(shell,'hidden');await flush();assert.equal(forward.cancelled,true);assert.ok(startX(animations.at(-1).animation)<0,'back uses reverse motion');
  emit('aco-theme-change');assert.equal(animations.at(-1).animation.cancelled,true,'theme transition cancels navigation motion');
  dialog.open=true;mutation(dialog,'open');await flush();const count=animations.length;mutation(dialog,'open');await flush();assert.equal(animations.length,count,'one enter per modal opening');dialog.open=false;mutation(dialog,'open');await flush();assert.equal(animations.at(-1).animation.cancelled,true);
  media.matches=true;media.change();history.pushState({page:'settings',homeDepth:1});records.hidden=true;settings.hidden=false;mutation(settings,'hidden');await flush();assert.equal(animations.length,count,'reduced motion preserves immediate navigation');
  media.matches=false;history.pushState({page:'usage-week',homeDepth:2});shell.hidden=true;week.hidden=false;mutation(week,'hidden');await flush();document.hidden=true;emit('visibilitychange');assert.equal(animations.at(-1).animation.cancelled,true,'backgrounding releases motion');
}

async function edgeScrollbar(){
  const{scrollThumb,EdgeScrollbar}=await import(url('edge-scrollbar.js'));
  assert.equal(scrollThumb(100,100,0,96),null);
  assert.equal(scrollThumb(0,100,0,96),null);
  assert.deepEqual(scrollThumb(100,400,150,96),{height:24,offset:36});
  assert.equal(scrollThumb(100,400,-30,96).offset,0);
  assert.equal(scrollThumb(100,400,999,96).offset,72);
  const frames=new Map(),events=new Map(),classes=new Set();let sequence=0;
  globalThis.requestAnimationFrame=fn=>{frames.set(++sequence,fn);return sequence;};globalThis.cancelAnimationFrame=id=>frames.delete(id);
  const flush=()=>{const current=[...frames.values()];frames.clear();current.forEach(fn=>fn());};
  const makeNode=()=>({hidden:false,style:{},children:[],className:'',setAttribute(){},append(node){this.children.push(node);},remove(){this.removed=true;}});
  const scroller=hidden=>({hidden,clientHeight:100,scrollHeight:400,scrollTop:0,children:[makeNode()],events:new Map(),
    closest(){return this.hidden?{}:null;},getClientRects(){return this.hidden?[]:[{}];},getBoundingClientRect(){return{top:80,bottom:180};},
    addEventListener(name,fn,options){this.events.set(name,{fn,options});},removeEventListener(name){this.events.delete(name);}});
  const record=scroller(false),settings=scroller(true),detail=scroller(true),body=makeNode();body.classList={contains:key=>classes.has(key)};
  const subpages=['#batteryInfoPanel>.page-scroll','#batteryHistoryScroll','#batterySnapshotScroll','#advancedPage>.page-scroll','#advancedInfoPage>.page-scroll'];
  const scrollers=new Map([['#recordsPage>.record-scroll',record],['#settingsPanel>.page-scroll',settings],['#detailScroll',detail],...subpages.map(selector=>[selector,scroller(true)])]);
  for(const node of scrollers.values())node.parentElement=makeNode();
  const appShell=makeNode();
  globalThis.document={body,hidden:false,querySelector:selector=>scrollers.get(selector),getElementById:key=>key==='appShell'?appShell:null,createElement:makeNode,
    addEventListener:(name,fn)=>events.set(name,fn),removeEventListener:name=>events.delete(name)};
  globalThis.window={innerHeight:240,addEventListener:(name,fn)=>events.set(name,fn),removeEventListener:name=>events.delete(name)};
  globalThis.ResizeObserver=class{constructor(fn){this.fn=fn;this.nodes=[];}observe(node){this.nodes.push(node);}disconnect(){this.closed=true;}};
  globalThis.MutationObserver=class{constructor(fn){this.fn=fn;this.nodes=[];}observe(node,options){assert.deepEqual(options.attributeFilter,['hidden','class']);assert.ok(!options.subtree);this.nodes.push(node);}disconnect(){this.closed=true;}};
  const bar=new EdgeScrollbar();flush();assert.equal(bar.track.hidden,false);
  for(const node of [record,settings,detail])assert.equal(node.events.get('scroll').options.passive,true);
  record.scrollTop=150;record.events.get('scroll').fn();record.events.get('scroll').fn();assert.equal(frames.size,1,'scroll updates batch into one animation frame');flush();assert.equal(bar.thumb.style.transform,'translateY(36px)');
  record.hidden=true;settings.hidden=false;settings.scrollHeight=100;bar.visibility.fn();flush();assert.equal(bar.track.hidden,true,'short page hides scrollbar');
  settings.hidden=true;detail.hidden=false;bar.visibility.fn();flush();assert.equal(bar.track.hidden,false);
  classes.add('chartExpanded');bar.visibility.fn();flush();assert.equal(bar.track.hidden,true,'fullscreen chart hides page indicator');
  classes.clear();detail.hidden=true;bar.visibility.fn();flush();assert.equal(bar.track.hidden,true);
  for(const selector of subpages){
    const node=scrollers.get(selector);assert.ok(bar.visibility.nodes.includes(node.parentElement));
    node.hidden=false;node.scrollTop=150;node.events.get('scroll').fn();flush();
    assert.equal(bar.track.hidden,false,selector);assert.equal(bar.thumb.style.transform,'translateY(36px)');
    node.hidden=true;
  }
  bar.destroy();assert.equal(bar.track.removed,true);assert.equal(record.events.size,0);assert.equal(bar.resize.closed,true);assert.equal(bar.visibility.closed,true);
}

runCases([startupProgress,requestTimeout,settingsPageOpening,usageIconsAfterResume,themeAndSystemBars,navigationMotion,edgeScrollbar])
  .then(()=>console.log('UI shell: startup, timeout, app icon resume, theme/bars, navigation motion and edge scrollbar passed'))
  .catch(error=>{console.error(error);process.exitCode=1;});
