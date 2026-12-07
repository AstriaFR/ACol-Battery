import{valid,fmt,renderRecordHeading,capacityChange,duration,el}from'./record-display.js';
import{createRecords}from'./records.js';
import{prepareRecordDetail}from'./record-detail-data.js';
import{installPageDepth}from'./page-navigation.js';
import{installPageMotion}from'./page-motion.js';
import{installLineFitting}from'./fit-lines.js';
import{exec,validateApiArgs,fullScreen,cancelTopDialog,readAppIcons,requestDischargeNotificationPermission}from'./root-bridge.js';
import{LiveChannel,DETAIL_WATCH_MODE,BATTERY_INFO_WATCH_MODE,HOME_WATCH_MODE,SETTINGS_WATCH_MODE,SUMMARY_WATCH_MODE,LIVE_READING_REFRESH_MS}from'./live-channel.js';
import{DEFAULT_SETTINGS,setChartSettings}from'./config.js';
import{isFavoriteRecord}from'./preferences.js';
import{SettingsPanel}from'./settings-panel.js';
import{BatteryInfoPanel}from'./battery-info.js';
import{ThemeController}from'./theme.js';
import{EdgeScrollbar}from'./edge-scrollbar.js';
import{HomeUsagePanel}from'./home-usage.js';
import{readUsagePage,usagePages,usageRoots,usageState}from'./usage-navigation.js';
const $=id=>document.getElementById(id),command='/data/adb/aco_battery_app/runtime/bin/curve-client';
function updateText(id,value){const node=$(id);if(node.textContent!==value)node.textContent=value;}
const edgeScrollbar=new EdgeScrollbar();
const baseUrl=()=>`${location.pathname}${location.search}`;
const pageUrl=tab=>baseUrl()+(tab==='home'?'':'#'+tab);
installPageDepth();
installPageMotion();
installLineFitting();
const startTab=location.hash==='#settings'?'settings':location.hash==='#records'?'records':'home';
history.replaceState({page:'home'},'',baseUrl());
const tabButtons=[...document.querySelectorAll('[data-tab]')];
let activeTab='home';
for(const type of['selectstart','copy','cut','contextmenu','dragstart'])document.addEventListener(type,e=>e.preventDefault(),{capture:true});
// Cancel native press defaults without blocking touch-action scrolling.
document.addEventListener('pointerdown',e=>{
  if(e.pointerType==='touch'&&!e.target.closest('input[type=number],.monitor-opacity,textarea,[contenteditable=true]'))e.preventDefault();
},{capture:true,passive:false});
document.addEventListener('selectionchange',()=>{const selection=getSelection();if(selection?.rangeCount)selection.removeAllRanges();});
document.addEventListener('keydown',e=>{if((e.ctrlKey||e.metaKey)&&['a','c','x'].includes(e.key.toLowerCase()))e.preventDefault();});
const liveChannel=new LiveChannel();
liveChannel.setMode(HOME_WATCH_MODE);
let lastStatus=null,pollTimer,liveBusy=false,queuedPoll=false,usageNavigation=0;
let detailPage,batteryHistory,usageDetails,pendingPanel;
const batteryHistoryRoots={'battery-history':'batteryHistoryPanel','battery-history-detail':'batteryHistoryDetail','battery-history-trend':'batteryTrendPanel'};
function connectionMessage(fallback){try{return window.AcoNative?.connectionStatus?.()||fallback;}catch{return fallback;}}
function renderInitialStatus(){
  if(!window.__acoPageReady||lastStatus||liveChannel.latest||document.hidden||history.state?.page!=='home'||$('appShell').hidden||$('homePage').hidden)return;
  let status;
  try{status=JSON.parse(window.AcoNative?.takeInitialStatus?.()||'null');}catch{return;}
  if(status?.ok!==true||status.recorderReady===false||status.frameworkHealthy===false||!status.reading)return;
  lastStatus=status;
  renderStatus(status);
}
window.addEventListener('aco-connection',event=>{
  const warning=$('warning');
  if(warning.dataset.startupError)return;
  if(event.detail){warning.textContent=event.detail;return;}
  if(!lastStatus&&!liveChannel.latest)warning.textContent='';
  renderInitialStatus();
});
$('warning').textContent=connectionMessage('');
let uiSettings={...DEFAULT_SETTINGS};
function syncTheme(){
  const kind=recordsView.kind,flow=detailPage?.data?.record.kind??(kind==='all'?(lastStatus?.state===0?'discharge':'charge'):kind==='game'?'discharge':kind);
  document.body.dataset.flow=flow;
}
function toast(text){$('toast').textContent=text;$('toast').hidden=false;clearTimeout(toast.timer);toast.timer=setTimeout(()=>$('toast').hidden=true,4500);}
async function api(action,...args){
  validateApiArgs(action,args);
  if(action==='status')return liveChannel.status();
  if(action==='live'){const packet=await liveChannel.live(args);if(!args[0]||'record'in packet)return packet;}
  const result=await exec(`${command} ${action} ${args.join(' ')}`);
  if(Number(result.errno)!==0)throw Error(result.stderr?.trim()||'操作未能完成，请重试。');
  const data=JSON.parse(result.stdout.trim());if(!data.ok){const error=Error(data.error||'未能取得电池数据，请重新初始化。');throw error;}return data;
}
function lazyPanel(load){
  let pending;
  return()=>pending??=load().catch(error=>{pending=null;throw error;});
}
const importDetail=()=>import('./record-detail.js');
const importBatteryHistory=()=>import('./battery-history.js');
const importUsageDetails=()=>import('./usage-details.js');
const warmModules=[importDetail,importUsageDetails,importBatteryHistory];
let warming=false;
function warmPanelCode(){
  if(warming||!warmModules.length||document.hidden||activeTab!=='home'||$('appShell').hidden)return;
  warming=true;
  const load=async()=>{
    try{
      if(!document.hidden&&activeTab==='home'&&!$('appShell').hidden)await warmModules.shift()();
    }catch{}finally{warming=false;}
  };
  if(typeof requestIdleCallback==='function')requestIdleCallback(load);else setTimeout(load,200);
}
function closePendingPanel(hide=true){
  if(!pendingPanel)return;
  const{root,status}=pendingPanel;pendingPanel=null;
  delete root.dataset.panelLoading;delete root.dataset.recordPending;root.removeAttribute('aria-busy');status.remove();if(hide)root.hidden=true;
}
function showPendingPanel(id,record){
  closePendingPanel();const root=$(id),status=document.createElement('div');
  status.className='small panel-loading-status';status.setAttribute('role','status');status.textContent='正在加载…';
  if(id==='detail'){
    root.dataset.recordPending='';renderRecordHeading(record);const fav=$('detailFavorite');if(fav){const on=Number.isSafeInteger(record?.id)&&record.id>0&&isFavoriteRecord(record.id);fav.disabled=!(Number.isSafeInteger(record?.id)&&record.id>0);fav.setAttribute('aria-pressed',String(on));fav.setAttribute('aria-label',on?'取消收藏':'收藏记录');fav.title=on?'取消收藏':'收藏记录';}$('detailScroll').scrollTop=0;
    if(record){
      status.classList.add('record-entry-summary');status.replaceChildren();
      const elapsed=record.end_elapsed-record.start_elapsed;
      for(const [label,value] of [[record.active?'电量':'结束电量',valid(record.pct_end)?fmt(record.pct_end)+'%':'—'],
        ['容量变化',capacityChange(record)+' mAh'],['记录时长',valid(elapsed)?duration(elapsed):'—']]){
        const metric=el('div');metric.append(el('strong',value),el('small',label));status.append(metric);
      }
    }
    $('summary').before(status);
  }else{root.dataset.panelLoading='true';root.append(status);}
  root.setAttribute('aria-busy','true');root.hidden=false;pendingPanel={root,status};
}
const loadDetail=lazyPanel(async()=>{
  const{createRecordDetail}=await importDetail();
  const panel=createRecordDetail({api,liveChannel,toast,fullScreen,readAppIcons,
    beforeOpen(){usageDetails?.close();batteryHistory?.close();batteryPanel.close();},
    onShow(){if(pendingPanel?.root===$('detail'))closePendingPanel(false);syncTheme();},onRefresh:()=>schedulePoll(0),onSettings:applySettings,onFavoriteChange:()=>recordsView.syncFavorites()});
  panel.setStatus(lastStatus);panel.setSettings(uiSettings);panel.bind();return detailPage=panel;
});
async function openRecord(id,record){
  const navigation=++usageNavigation;
  if(history.state?.page!=='record'||history.state.id!==id)history.pushState({page:'record',id},'',pageUrl('record-'+id));
  const reads=prepareRecordDetail(api,id,record);
  $('appShell').hidden=true;
  showPendingPanel('detail',record);
  try{
    const panel=detailPage??await loadDetail();
    if(navigation===usageNavigation)await panel.open(id,record,reads);
  }catch(error){
    if(navigation!==usageNavigation)return;
    if(pendingPanel){pendingPanel.status.classList.remove('record-entry-summary');pendingPanel.status.textContent=error.message;}
    else toast(error.message);
  }
}
const recordsView=createRecords({api,liveChannel,toast,getSettings:()=>uiSettings,getStatus:()=>lastStatus,getDetail:()=>detailPage?.data,
  getTab:()=>activeTab,openRecord,onKindChange:syncTheme,
  pauseRemaining:()=>detailPage?.pauseRemaining(),onDialogClose(){schedulePoll(0);},
  onDeleted:id=>detailPage?.removeCaches(id),onRefresh:()=>schedulePoll(0)});
const settingsPanel=new SettingsPanel(api,(value,result)=>{if(result?.removed>0)recordsView.invalidate();applySettings(value);refresh();},requestDischargeNotificationPermission);
const settingsChildren={
  'advanced':{id:'advancedPage',action:'oplus_votes',load:lazyPanel(async()=> (await import('./advanced-settings.js')).createAdvancedPage(api,settingsPanel))},
  'monitor-appearance':{id:'monitorAppearancePage',action:'monitor_appearance',load:lazyPanel(async()=> (await import('./monitor-appearance.js')).createMonitorAppearancePage(api,settingsPanel))},
  'game-metrics':{id:'gameMetricsPage',action:'game_metrics',load:lazyPanel(async()=> (await import('./game-metrics.js')).createGameMetricsPage(api))},
  'cool-down-details':{id:'coolDownDetailsPage',action:'cool_down_details',load:lazyPanel(async()=> (await import('./cool-down-details.js')).createCoolDownDetailsPage(api))}
};
function closeSettingsChildren(keep){
  for(const [page,entry] of Object.entries(settingsChildren))if(page!==keep)entry.panel?.close();
  if(keep!=='advanced-info')$('advancedInfoPage').hidden=true;
}
function inSettingsChild(){return Object.hasOwn(settingsChildren,history.state?.page)||history.state?.page==='advanced-info';}
const batteryPanel=new BatteryInfoPanel();
const homeUsage=new HomeUsagePanel(api);
const loadBatteryHistory=lazyPanel(async()=>{
  const{BatteryHistoryPanel}=await importBatteryHistory();
  return batteryHistory=new BatteryHistoryPanel(api,(state,push)=>openBatteryHistory(state,push),()=>window.__acoBack(),fullScreen);
});
const loadUsageDetails=lazyPanel(async()=>{
  const{UsageDetailsPanel}=await importUsageDetails();
  const panel=new UsageDetailsPanel(api,()=>homeUsage.cache,(state,push)=>openUsage(state,push));
  panel.dayChart.onDeleteDay=day=>askUsageDelete({day});
  panel.weekChart.onDeleteWeek=week=>askUsageDelete({day:week.start,week:true});
  return usageDetails=panel;
});
homeUsage.onDataChange=day=>usageDetails?.refresh(day);
let usageDeleteTarget=null,usageDeleteBusy=false;
const askUsageDelete=target=>{
  if(usageDeleteBusy||$('usageDeleteConfirm').open)return;
  usageDeleteTarget=target;
  $('usageDeleteTitle').textContent=target.week?'删除整周使用时间数据？':'删除当天使用时间数据？';
  $('usageDeleteText').textContent=target.week
    ?'将删除这一周（周一至周日）的使用时间和应用明细，并从月统计中移除。删除后不再自动采集这些日期的数据，充放电记录不受影响'
    :'将删除这一天的使用时间和应用明细，并从周、月统计中移除。删除后不再自动采集该日数据，充放电记录不受影响';
  $('usageDeleteConfirm').showModal();$('usageDeleteCancel').focus({preventScroll:true});
};
$('usageDeleteCancel').onclick=()=>$('usageDeleteConfirm').close();
$('usageDeleteConfirm').addEventListener('cancel',event=>{if(usageDeleteBusy)event.preventDefault();});
$('usageDeleteApply').onclick=async()=>{
  if(usageDeleteBusy||!usageDeleteTarget)return;
  const {day,week}=usageDeleteTarget,button=$('usageDeleteApply');usageDeleteBusy=true;button.disabled=true;
  homeUsage.pause();
  try{
    const days=await (week?homeUsage.cache.deleteWeek(day):homeUsage.cache.deleteDay(day));
    for(const date of days)usageDetails.hourSelections.delete(date);
    if(days.includes(homeUsage.day))await homeUsage.display(homeUsage.day);
    await usageDetails.refresh(day);$('usageDeleteConfirm').close();toast(week?'整周使用时间数据已删除':'当天使用时间数据已删除');
  }catch(error){toast(error.message);}
  finally{usageDeleteBusy=false;button.disabled=false;homeUsage.lastStarted=0;homeUsage.resume(true);}
};

function updateThemeControl({step,dark}){
  const button=$('themeToggle');if(!button)return;
  button.dataset.mode=step;button.setAttribute('aria-label',step==='auto'?'主题：跟随系统':'主题：手动'+(dark?'暗色':'亮色'));
  button.title=button.getAttribute('aria-label');
}
let themeUiReady=false;
const themeController=new ThemeController(state=>{
  updateThemeControl(state);
  if(!themeUiReady||!state.darkChanged)return;
  try{
    detailPage?.theme();
    batteryHistory?.refreshTheme();
  }catch(error){console.error('Theme redraw failed',error);}
});
$('themeToggle').onclick=()=>themeController.cycle();
settingsPanel.onResetUi=()=>themeController.reset();
$('resetSettings').onclick=async()=>{if(await settingsPanel.resetDefaults())toast('已恢复默认设置');};
try{
  const versionName=window.AcoNative?.appVersionName?.();
  if(versionName)updateText('settingsVersionName',` ${versionName}`);
}catch{}
function showTab(tab){
  activeTab=tab;document.body.dataset.tab=tab;
  $('homePage').hidden=tab!=='home';
  $('recordsPage').hidden=tab!=='records';
  $('settingsPanel').hidden=tab!=='settings';
  for(const button of tabButtons){
    const selected=button.dataset.tab===tab;
    button.classList.toggle('selected',selected);
    if(selected)button.setAttribute('aria-current','page');else button.removeAttribute('aria-current');
  }
  document.title=tab==='home'?'ACol 电池':tab==='records'?'记录 · ACol 电池':'设置 · ACol 电池';
}
async function activateTab(tab){
  const navigation=++usageNavigation;closePendingPanel();usageDetails?.close();
  batteryHistory?.close();batteryPanel.close();
  settingsPanel.closeEditor();closeSettingsChildren();
  liveChannel.setMode(tab==='home'?HOME_WATCH_MODE:tab==='settings'?SETTINGS_WATCH_MODE:SUMMARY_WATCH_MODE);
  if(!document.hidden)liveChannel.open();
  const settingsRead=tab==='settings'?settingsPanel.open(lastStatus||liveChannel.latest?uiSettings:null):null;
  await detailPage?.close();if(navigation!==usageNavigation)return;
  $('appShell').hidden=false;
  showTab(tab);
  if(tab==='home')homeUsage.prioritize(null);
  syncTheme();
  if(tab==='records'){recordsView.open();schedulePoll(0);}
  else if(tab==='settings'){schedulePoll(0);await settingsRead;}
  else refresh();
}
async function requestTab(tab){
  const navigation=++usageNavigation;
  if(tab===activeTab&&history.state?.page===tab&&!$('appShell').hidden){
    const scroller=tab==='records'?$('recordsPage').querySelector('.record-scroll'):tab==='settings'?$('settingsPanel').querySelector('.page-scroll'):null;
    scroller?.scrollTo({top:0,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'instant':'smooth'});
    return;
  }
  if(activeTab==='settings'&&tab!=='settings'&&!await settingsPanel.flush()){toast('设置未能保存，请重试。');return;}
  if(navigation!==usageNavigation)return;
  if(history.state?.page!==tab)history.pushState({page:tab},'',pageUrl(tab));
  await activateTab(tab);
}
for(const button of tabButtons)button.onclick=()=>requestTab(button.dataset.tab);
window.__acoOpenSettings=()=>requestTab('settings');
window.__acoBack=()=>{
  if(cancelTopDialog())return'handled';
  if(usageDetails&&(usageDetails.dayChart.tip&&!usageDetails.dayChart.tipHost||usageDetails.appChart.tip)){usageDetails.hideTips();return'handled';}
  if(homeUsage.tip){homeUsage.hideTip();return'handled';}
  if(detailPage?.backFullscreen()||batteryHistory?.backFullscreen())return'handled';
  if(history.state?.page&&history.state.page!=='home'){history.back();return'handled';}
  // Recover a visible child page even if its browser history state was lost.
  if(activeTab!=='home'||batteryPanel.active||batteryHistory?.active||!$('detail').hidden||usageDetails?.state){showHome();return'handled';}
  return $('appShell').hidden?'wait':'home';
};
function applySettings(value){
  const next={...DEFAULT_SETTINGS,...value};
  if(JSON.stringify(next)===JSON.stringify(uiSettings))return;
  uiSettings=next;setChartSettings(next);
  $('showSmallLabel').textContent=`显示 ≤${next.hidePct}%`;
  detailPage?.setSettings(next);
}
async function showSettingsChild(page){
  const entry=settingsChildren[page];
  if(entry&&pendingPanel?.root===$(entry.id))return;
  if(entry?.panel?.active){entry.panel.handleHistory?.(history.state);return;}
  const navigation=++usageNavigation;
  clearTimeout(pollTimer);liveChannel.close();
  closePendingPanel();closeSettingsChildren(page);batteryPanel.close();$('appShell').hidden=true;
  if(page==='advanced')document.title='参数设置 · ACol 电池';
  if(page==='advanced-info'){$('advancedInfoPage').hidden=false;return;}
  const first=entry.panel?.busy?null:api(entry.action);
  showPendingPanel(entry.id);
  try{[entry.panel]=await Promise.all([entry.panel??entry.load(),first?.catch(()=>{})]);}
  catch(error){if(navigation===usageNavigation&&pendingPanel)pendingPanel.status.textContent=error.message;return;}
  if(navigation!==usageNavigation||history.state?.page!==page)return;
  closePendingPanel();
  await entry.panel.open(first);
  if(navigation===usageNavigation)entry.panel.handleHistory?.(history.state);
}
for(const [button,parent,page] of [
  ['openMonitorAppearance','settings','monitor-appearance'],['openGameMetrics','settings','game-metrics'],
  ['openAdvanced','settings','advanced'],['openBatteryParameters','battery-info','advanced'],['advancedInfo','advanced','advanced-info'],
  ['openCoolDownDetails','advanced-info','cool-down-details']
]){
  $(button).onclick=async event=>{
    event.preventDefault();
    if(parent==='settings'&&!await settingsPanel.flush()){toast('设置未能保存，请重试。');return;}
    if(history.state?.page!==parent)return;
    history.pushState({page},'',pageUrl(page));showSettingsChild(page);
  };
}
for(const button of ['monitorAppearanceBack','gameMetricsBack','advancedBack','advancedInfoBack','coolDownDetailsBack'])$(button).onclick=()=>window.__acoBack();
async function openBatteryInfo(){
  closePendingPanel();batteryHistory?.close();const navigation=++usageNavigation;usageDetails?.close();settingsPanel.closeEditor();
  document.title='电池信息 · ACol 电池';
  if(history.state?.page!=='battery-info')history.pushState({page:'battery-info'},'',`${location.pathname}${location.search}#battery-info`);
  const current=()=>navigation===usageNavigation&&history.state?.page==='battery-info';
  clearTimeout(pollTimer);
  liveChannel.setMode(BATTERY_INFO_WATCH_MODE);
  const first=liveChannel.live([0,0,0,recordsView.pollRequest().small],true).then(packet=>({packet}),error=>({error}));
  await detailPage?.close();if(!current())return;
  const showLoading=()=>{
    if(!current()||document.hidden)return;
    $('appShell').hidden=true;showPendingPanel('batteryInfoPanel');
  };
  const loadingTimer=$('appShell').hidden?undefined:setTimeout(showLoading,150);
  if(loadingTimer===undefined)showLoading();
  const {packet,error}=await first;
  clearTimeout(loadingTimer);
  if(!current()||document.hidden)return;
  $('appShell').hidden=true;
  batteryPanel.open(packet);
  if(pendingPanel?.root===$('batteryInfoPanel'))closePendingPanel(false);
  if(error)batteryPanel.error(error.message);
  batteryPanel.handleHistory(history.state);
  schedulePoll(error?1000:0);
}
$('openBatteryInfo').onclick=()=>{if(history.state?.page!=='battery-info')openBatteryInfo();};
$('batteryInfoBack').onclick=()=>window.__acoBack();
$('openBatteryHistory').onclick=()=>openBatteryHistory({page:'battery-history'},true);
for(const id of ['batteryHistoryBack','batterySnapshotBack','batteryTrendBack'])$(id).onclick=()=>window.__acoBack();
async function openBatteryHistory(state,push=false){
  const navigation=++usageNavigation;
  closePendingPanel();
  usageDetails?.close();batteryPanel.close();batteryHistory?.close();settingsPanel.closeEditor();
  clearTimeout(pollTimer);liveChannel.setMode(SUMMARY_WATCH_MODE);liveChannel.close();$('appShell').hidden=true;
  if(push)history.pushState(state,'',pageUrl(state.page));
  document.title=(state.page==='battery-history'?'电池历史记录':state.page==='battery-history-trend'?'电池健康趋势':'电池快照')+' · ACol 电池';
  const fresh=push&&state.page==='battery-history';
  let first=null;
  if(state.page==='battery-history-trend')first=api('battery_history_trend',0,0);
  else if(state.page==='battery-history-detail'&&!batteryHistory?.snapshots.has(state.id))first=api('battery_history_detail',state.id);
  else if(state.page==='battery-history'&&!batteryHistory?.saving&&!batteryHistory?.deleting&&
    (fresh||!batteryHistory?.loaded||batteryHistory.listDirty))first=api('battery_history',0,0);
  if(first||!batteryHistory)showPendingPanel(batteryHistoryRoots[state.page]);
  try{
    await Promise.all([batteryHistory??loadBatteryHistory(),detailPage?.close(),first?.catch(()=>{})]);
  }catch(error){
    if(navigation===usageNavigation&&pendingPanel)pendingPanel.status.textContent=error.message;
    return;
  }
  if(navigation!==usageNavigation)return;
  closePendingPanel(false);
  await batteryHistory.open(state,fresh,first);
}

function schedulePoll(delay=0){
  clearTimeout(pollTimer);if(document.hidden||inSettingsChild()||$('confirm').open||Object.hasOwn(batteryHistoryRoots,history.state?.page))return;
  if(liveChannel.mode===BATTERY_INFO_WATCH_MODE&&!batteryPanel.active)return;
  if(liveBusy){queuedPoll=true;return;}pollTimer=setTimeout(pollLive,delay);
}
function refresh(){recordsView.refresh();}
async function pollLive(){
  if(document.hidden||inSettingsChild()||$('confirm').open||Object.hasOwn(batteryHistoryRoots,history.state?.page))return;
  if(liveBusy||liveChannel.mode===DETAIL_WATCH_MODE&&detailPage?.busy||
    activeTab==='records'&&!$('appShell').hidden&&recordsView.busy){schedulePoll(200);return;}
  liveBusy=true;queuedPoll=false;
  const mode=liveChannel.mode,settingsOnly=mode===SETTINGS_WATCH_MODE,navigation=usageNavigation;
  const started=performance.now(),snapshot=detailPage?.pollRequest()??{id:0,after:0},listSnapshot=recordsView.pollRequest(),infoMode=batteryPanel.active;
  const{id,after,token}=snapshot,{small}=listSnapshot;let failed=false;
  try{
    let packet=await api('live',id,after,0,small,(lastStatus?.session??-1)+1,0);
    if(navigation!==usageNavigation||mode!==liveChannel.mode||infoMode!==batteryPanel.active||batteryHistory?.active)return;
    if(settingsOnly){lastStatus=packet.status;renderStatus(lastStatus,true);return;}
    if(infoMode){batteryPanel.update(packet);return;}
    const initial=packet,points=[...(packet.points??[])];
    while(id&&valid(packet.nextAfter)&&detailPage.current(token,id)){
      packet=await api('live',id,packet.nextAfter,0,small,packet.status.session+1,0);points.push(...(packet.points??[]));
      if(navigation!==usageNavigation||mode!==liveChannel.mode)return;
    }
    packet={...initial,...packet,points,records:initial.records,total:initial.total,totalRecords:initial.totalRecords};
    lastStatus=packet.status;detailPage?.setStatus(lastStatus);renderStatus(lastStatus);homeUsage.connected();detailPage?.prune();warmPanelCode();
    await Promise.all([recordsView.receive(packet,listSnapshot),detailPage?.receive(packet,snapshot)]);
  }catch(error){
    if(navigation!==usageNavigation||mode!==liveChannel.mode||infoMode!==batteryPanel.active)return;failed=true;
    if(infoMode)batteryPanel.error(error.message);else{$('warning').textContent=connectionMessage(error.message);detailPage?.failure();}
  }finally{
    liveBusy=false;
    const currentMode=liveChannel.mode;
    const period=failed||!batteryPanel.active&&lastStatus?.interactive===false?5000:
      currentMode===HOME_WATCH_MODE?LIVE_READING_REFRESH_MS:currentMode===SETTINGS_WATCH_MODE?2000:1000;
    // Both page streams already arrive at the display refresh interval.
    const waitForNextReading=!failed&&(currentMode===BATTERY_INFO_WATCH_MODE||currentMode===DETAIL_WATCH_MODE);
    schedulePoll(queuedPoll||waitForNextReading?0:Math.max(100,period-(performance.now()-started)));
  }
}
function renderStatus(s,settingsOnly=false){
  if(settingsOnly&&s.frameworkHealthy!==false&&s.recorderReady!==false)settingsPanel.recoverFromStatus(s.settings);
  applySettings(s.settings);settingsPanel.updateRecording(s.recordingEnabled,s.recordingProblem);settingsPanel.updateDischargeNotification(s.settings?.dischargeNotificationEnabled);settingsPanel.updateFast(s.fastEnabled);settingsPanel.updatePowerDisplay(s.powerDisplayEnabled,s.powerDisplayError);
  if(s.recorderReady!==false)recordsView.preload();
  if(settingsOnly)return;
  syncTheme();
  if($('homePage').hidden||$('appShell').hidden)return;
  const r=s.reading??{};
  document.querySelector('.live').dataset.flow=s.state===0?'discharge':'charge';
  updateText('livePct',fmt(r.pct));updateText('liveRm',fmt(r.rm));
  const cells=r.cellCount??s.cellCount;
  const current=valid(r.displayCurrent)?r.displayCurrent:valid(r.current)?r.current*(cells===2?2:1):null;
  const amps=valid(current)&&Math.abs(current)>=1000,currentUnit=amps?'A':'mA';
  updateText('liveCurrent',valid(current)?(Math.abs(current)/(amps?1000:1)).toFixed(amps?2:0):'—');
  updateText('liveCurrentUnit',currentUnit);
  $('liveCurrent').parentElement.dataset.flow=valid(current)&&current!==0?(current>0?'charge':'discharge'):'';
  const voltage=cells===2?(valid(r.cell1)&&valid(r.cell2)?(r.cell1+r.cell2)/2:r.voltage):valid(r.cell1)?r.cell1:r.voltage;
  updateText('liveVoltage',valid(voltage)?(voltage/1000).toFixed(2):'—');
  $('liveVoltage').setAttribute('aria-label',`${cells===2?'电芯平均':'电池'}电压 ${valid(voltage)?(voltage/1000).toFixed(2):'未知'} V`);
  updateText('liveTemp',valid(r.temp)?r.temp.toFixed(1):'—');
  const flow=valid(r.power)&&r.power!==0?(r.power>0?'charge':'discharge'):s.state===0?'discharge':'charge';
  $('livePower').dataset.flow=flow;
  $('livePower').parentElement.dataset.flow=valid(r.power)&&r.power!==0?flow:'';
  updateText('livePower',valid(r.power)?Math.abs(r.power).toFixed(2):'—');
  $('livePower').setAttribute('aria-label',`${flow==='charge'?'充电':'放电'}功率 ${valid(r.power)?fmt(Math.abs(r.power),2):'—'} W`);
  const recording=s.recordingEnabled!==false||s.fastEnabled;
  const warnings=[];if(!recording)warnings.push(s.recordingProblem?`${s.recordingProblem}，记录已关闭，可在设置中重新开启。`:'记录已停止。');if(!(s.capabilities&1))warnings.push('休眠采样受限，不能保证深度休眠期间准时采样。');if(!(s.capabilities&2))warnings.push('电源检测可能延迟。');if(!(s.capabilities&4))warnings.push('唤醒锁不可用。');
  if(s.frameworkHealthy===false)warnings.push('系统服务已断开，后台正在自动恢复。');
  if(recording&&s.readingRecoveryProblem)warnings.push(`${s.readingRecoveryProblem}，后台正在重试。`);
  if(s.powerStateAvailable===false&&recording||r.onlineKnown===false)warnings.push('充电连接状态待确认，采样暂停并自动重试。');
  else{if(s.error)warnings.push('采样异常。');if(r.error)warnings.push('电池数据读取失败。');}if(s.usageError&&s.state===0&&recording)warnings.push('应用统计暂不可用。');
  if((s.screenStateAvailable??s.screenStateKnown)===false)warnings.push('屏幕状态暂不可用，等待状态恢复。');
  else if(s.screenEventApi==='state_poll'||s.screenError)warnings.push('屏幕事件通知受限，亮息屏切换可能延迟。');
  $('warning').textContent=warnings.join('\n');
}
async function openUsage(state,push=null){
  const navigation=++usageNavigation,day=Number(state.day),isApp=state.page==='usage-app'||state.page==='usage-app-week';
  if(!Number.isFinite(day)||day<0||day> Date.now()||!usagePages.has(state.page)||isApp&&(typeof state.pkg!=='string'||!state.pkg||state.pkg.length>256))return;
  if(activeTab==='settings'&&!await settingsPanel.flush()){toast('设置未能保存，请重试。');return;}
  if(navigation!==usageNavigation)return;
  closePendingPanel();
  batteryHistory?.close();batteryPanel.close();settingsPanel.closeEditor();liveChannel.setMode(SUMMARY_WATCH_MODE);
  const pageState=usageState({...state,day});
  homeUsage.prioritize(pageState.day);
  const cache=homeUsage.cache;
  const first=readUsagePage(cache,pageState);
  const panel=usageDetails??loadUsageDetails();
  if(push===true)history.pushState(pageState,'',pageUrl(state.page));else if(push===false)history.replaceState(pageState,'',pageUrl(state.page));
  document.title=state.page==='usage-app-week'?'应用周使用时间 · ACol 电池':isApp?'应用使用时间 · ACol 电池':state.page==='usage-month'?'月使用时间 · ACol 电池':state.page==='usage-week'?'周使用时间 · ACol 电池':'使用时间 · ACol 电池';
  $('appShell').hidden=true;
  if(usageDetails?.state?.page!==state.page){
    usageDetails?.close();
    showPendingPanel(usageRoots[state.page]);
  }
  try{await Promise.all([panel,detailPage?.close(),first.catch(()=>{})]);}
  catch(error){
    if(navigation===usageNavigation&&pendingPanel)pendingPanel.status.textContent=error.message;
    return;
  }
  if(navigation!==usageNavigation)return;
  closePendingPanel(false);
  await usageDetails.open(pageState,cache===homeUsage.cache?first:null);if(navigation===usageNavigation)refresh();
}
$('openUsageDetails').onclick=()=>openUsage({page:'usage-day',day:homeUsage.day},true);
for(const id of ['usageBack','usageAppBack','usageWeekBack','usageMonthBack','usageAppWeekBack'])$(id).onclick=()=>window.__acoBack();
for(const button of document.querySelectorAll('.page-home'))button.onclick=()=>returnHome();
window.__acoGoHome=returnHome;
for(const [id,method]of [['openErrorLogs','openErrorLogs'],['clearAllData','clearAllData'],['backupAllData','backupAllData'],['restoreAllData','restoreAllData']])$(id).onclick=async()=>{
  if(!await settingsPanel.flush()){toast('设置未能保存，请重试。');return;}
  const bridge=window.AcoNative;if(typeof bridge?.[method]!=='function'){toast('当前应用入口不可用，请重新打开应用。');return;}
  bridge[method]();
};
async function returnHome(){
  if(activeTab==='settings'&&!await settingsPanel.flush()){toast('设置未能保存，请重试。');return;}
  history.replaceState({page:'home'},'',baseUrl());
  await showHome();
}
async function showHome(){
  if(activeTab==='settings'&&!await settingsPanel.flush()){toast('设置未能保存，请重试。');return false;}
  await activateTab('home');return true;
}
async function applyHistory(state){
  detailPage?.syncHistory();recordsView.syncHistory();
  const page=state?.page??'home';
  if(inSettingsChild()){await showSettingsChild(page);return;}
  const leavingSettingsChild=$('appShell').hidden&&activeTab==='settings';
  closeSettingsChildren();
  if(usagePages.has(page)){await openUsage(state);return;}
  if(page==='battery-history'||page==='battery-history-detail'||page==='battery-history-trend'){await openBatteryHistory(state);return;}
  if(page==='battery-info'){if(batteryPanel.active)batteryPanel.handleHistory(state);else await openBatteryInfo();return;}
  if(page==='record'){settingsPanel.closeEditor();if(detailPage?.id!==state.id)openRecord(state.id,recordsView.find(state.id));return;}
  if(page==='settings'){if(activeTab!=='settings'||leavingSettingsChild)await activateTab('settings');if(history.state?.page==='settings')settingsPanel.handleHistory(state);return;}
  if(activeTab==='settings'&&!await settingsPanel.flush()){
    history.pushState({page:'settings'},'',pageUrl('settings'));$('appShell').hidden=false;showTab('settings');toast('设置未能保存，请重试。');return;
  }
  await activateTab(page==='records'?'records':'home');
}
$('back').onclick=()=>window.__acoBack();
window.addEventListener('popstate',event=>applyHistory(event.state));
function resumeForeground(){
  if(settingsChildren.advanced.panel?.active)settingsChildren.advanced.panel.resume();
  else if(history.state?.page==='battery-info'&&!batteryPanel.active)openBatteryInfo();
  else{renderInitialStatus();refresh();detailPage?.resume();}
}
document.addEventListener('visibilitychange',()=>{clearTimeout(pollTimer);if(document.hidden){settingsChildren.advanced.panel?.pause();detailPage?.pause();settingsPanel.flush();liveChannel.close();}else resumeForeground();});
window.addEventListener('pagehide',()=>{clearTimeout(pollTimer);settingsChildren.advanced.panel?.pause();detailPage?.pause();settingsPanel.flush();liveChannel.close();});
window.addEventListener('pageshow',e=>{if(e.persisted)resumeForeground();});
recordsView.bind();
themeUiReady=true;
window.__acoPageReady=true;
if(startTab!=='home'){
  history.pushState({page:startTab},'',pageUrl(startTab));
  activateTab(startTab).catch(()=>{});
}else if(!document.hidden){
  renderInitialStatus();
  liveChannel.open();
}
refresh();
