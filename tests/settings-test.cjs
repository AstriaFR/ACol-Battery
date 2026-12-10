const path=require('node:path'),assert=require('node:assert/strict'),fs=require('node:fs');
const{pathToFileURL}=require('node:url');
const{runCases}=require('./helpers.cjs');

const webroot=path.join(__dirname,'../src/main/assets/webroot');
const url=name=>pathToFileURL(path.join(webroot,name)).href;

async function samplingSettings(){
  const {DEFAULT_SETTINGS,encodeSettings,settingsKeys}=await import(url('config.js'));
  const {SettingsPanel}=await import(url('settings-panel.js'));
  globalThis.window={};
  const {validateApiArgs}=await import(url('root-bridge.js'));

  assert.equal(encodeSettings({...DEFAULT_SETTINGS,energyWh:null})[14],10001);
  for(const value of [0,25.34,100])assert.equal(encodeSettings({...DEFAULT_SETTINGS,energyWh:value})[14],Math.round(value*100));
  for(const value of [-0.01,100.01,1.001])assert.throws(()=>encodeSettings({...DEFAULT_SETTINGS,energyWh:value}));
  assert.equal(encodeSettings({...DEFAULT_SETTINGS,gaugeIntervalOverride:true})[15],1);
  assert.equal(encodeSettings({...DEFAULT_SETTINGS,gaugeIntervalOverride:false})[15],0);
  assert.throws(()=>encodeSettings({...DEFAULT_SETTINGS,gaugeIntervalOverride:1}));
  for(const value of [1,120])assert.equal(encodeSettings({...DEFAULT_SETTINGS,screenOffMinutes:value})[9],value);
  for(const value of [0,121,1.5])assert.throws(()=>encodeSettings({...DEFAULT_SETTINGS,screenOffMinutes:value}));

  const limits={...DEFAULT_SETTINGS,voltageMin:0,voltageMax:5,tempMin:-20,tempMax:100};
  assert.deepEqual(encodeSettings(limits).slice(4,8),[0,500,0,120]);
  for(const setting of [{voltageMin:-0.01},{voltageMax:5.01},{voltageMin:5},{tempMin:-21},{tempMax:101},{tempMin:100}]){
    assert.throws(()=>encodeSettings({...limits,...setting}));
  }
  for(const [key,index] of [['fastSeconds',10],['performanceSeconds',13]]){
    for(const value of [0.5,1.1,20])assert.equal(encodeSettings({...DEFAULT_SETTINGS,[key]:value})[index],value);
    for(const value of [0,0.4,20.1,1.05,NaN,'2'])assert.throws(()=>encodeSettings({...DEFAULT_SETTINGS,[key]:value}));
  }

  const request=[...encodeSettings({...DEFAULT_SETTINGS,fastSeconds:0.6,performanceSeconds:0.7}),0];
  assert.doesNotThrow(()=>validateApiArgs('set_settings',request));
  for(const value of [1,1.5,10])assert.equal(encodeSettings({...DEFAULT_SETTINGS,chargeSeconds:value})[12],value);
for(const value of [0.9,10.1,1.05,NaN,'2'])assert.throws(()=>encodeSettings({...DEFAULT_SETTINGS,chargeSeconds:value}));
  for(const [index,value] of [[10,0.65],[12,3.55],[13,0.75],[13,'0.7;id']]){
    const bad=[...request];bad[index]=value;
    assert.throws(()=>validateApiArgs('set_settings',bad),/参数无效/);
  }
  assert.throws(()=>validateApiArgs('set_recording',[0.7]),/参数无效/);

  const html=fs.readFileSync(path.join(webroot,'index.html'),'utf8');
  const names=new Set([...html.matchAll(/<input[^>]*\bname="([^"]+)"/g)].map(m=>m[1]));
  for(const key of settingsKeys)assert.ok(names.has(key),`Missing settings input ${key}`);

  for(const key of ['fastSeconds','performanceSeconds']){
    let accepted=false,dismissed=false,saved;
    const draft=key==='performanceSeconds'?'0.7':'0.6',index=key==='performanceSeconds'?13:10;
    const nodes={keypadTitle:{textContent:key},keypadApply:{disabled:false},keypadRestore:{disabled:false}};
    globalThis.document={getElementById:id=>nodes[id]};
    const panel=Object.create(SettingsPanel.prototype);
    panel.ready=true;panel.editor={key,draft,field:{value:'10'}};
    panel.values=()=>({...DEFAULT_SETTINGS,[key]:Number(panel.editor.field.value)});
    panel.askChange=async()=>accepted;
    panel.api=async(action,...args)=>{
      assert.equal(action,'set_setting');validateApiArgs(action,args);assert.equal(args[0],index);saved=args[1];return{settings:{...panel.values(),[key]:saved}};
    };
    panel.onSaved=()=>{};panel.fill=settings=>{panel.editor.field.value=String(settings[key]);};panel.setStatus=()=>{};
    panel.editorError=text=>{throw Error(text);};panel.dismissEditor=()=>{dismissed=true;};
    await panel.commitEditor();assert.equal(panel.editor.field.value,'10');assert.equal(saved,undefined);assert.ok(!dismissed);
    accepted=true;await panel.commitEditor();assert.equal(panel.editor.field.value,draft);assert.equal(saved,Number(draft));assert.ok(dismissed);
  }

  const fields=Object.fromEntries(settingsKeys.map(key=>[key,{
    type:typeof DEFAULT_SETTINGS[key]==='boolean'?'checkbox':'number',value:'',checked:false,
    setAttribute(){},removeAttribute(){},checkValidity:()=>true,get valueAsNumber(){return Number(this.value);}
  }]));
  const panel=Object.create(SettingsPanel.prototype);panel.form={elements:{namedItem:key=>fields[key]}};
  panel.fill({...DEFAULT_SETTINGS,gaugeIntervalOverride:true});assert.equal(fields.gaugeIntervalOverride.checked,true);
  fields.gaugeIntervalOverride.checked=false;assert.equal(encodeSettings(panel.values())[15],0);
}

async function recordingControl(){
  const{SettingsPanel}=await import(url('settings-panel.js'));
  const hint={textContent:''};globalThis.document={getElementById:()=>hint};
  const panel=Object.create(SettingsPanel.prototype);panel.recording={};panel.updateFast=()=>{};
  panel.updateRecording(false,'未读到剩余容量');assert.equal(panel.recording.checked,false);assert.ok(hint.textContent.length>0);
  panel.recordingValue=false;panel.askRecording=async()=>true;panel.setStatus=message=>panel.lastError=message;panel.onSaved=()=>{};
  let reads=0;panel.api=async()=>{reads++;throw Error('未读到系统电量，记录保持关闭');};
  await panel.toggleRecording(true);assert.equal(reads,1);assert.equal(panel.recording.checked,false);assert.ok(panel.lastError.includes('记录保持关闭'));
  panel.api=async()=>{reads++;return{settings:{},recordingProblem:''};};
  await panel.toggleRecording(true);assert.equal(reads,2);assert.equal(panel.recording.checked,true);assert.equal(panel.recordingProblem,'');
}

async function restoreOneField(){
  const{SettingsPanel}=await import(url('settings-panel.js'));
  const{DEFAULT_SETTINGS,settingSlots}=await import(url('config.js'));
  const field={value:'1',min:'0',max:'20'},writes=[];
  const panel=Object.assign(Object.create(SettingsPanel.prototype),{
    ready:true,keypad:{open:false},form:{elements:{namedItem:()=>field}},
    flush:async()=>true,openEditor(editor){this.editor=editor;},
    writeSetting:async(...args)=>writes.push(args)
  });
  for(const [index,key] of settingSlots.entries()){
    if(!key||typeof DEFAULT_SETTINGS[key]==='boolean')continue;
    panel.edit(key,false);
    await panel.editor.restore();
    assert.deepEqual(writes.at(-1),['reset_setting',index]);
  }
}

async function selectionPreferences(){
  const storage=new Map();
  globalThis.localStorage={getItem:key=>storage.has(key)?storage.get(key):null,setItem:(key,value)=>storage.set(key,String(value))};
  globalThis.document={documentElement:{dataset:{theme:'light'}}};
  const{loadSelection,saveSelection}=await import(url('preferences.js'));
  const available=['rm','pct','voltage','power','temp','energy'];
  for(const kind of ['game','discharge']){
    const selected=new Set(['rm','energy']);
    assert.ok(saveSelection(kind,selected,available));
    selected.delete('energy');assert.ok(saveSelection(kind,selected,available));
    assert.ok(!loadSelection(kind,available).has('energy'),'explicit legend choices are preserved');
  }
  storage.clear();
  storage.set('battery_curves.legend.game',JSON.stringify(['rm','power']));
  const migrated=loadSelection('game',available);
  assert.ok(migrated.has('rm')&&migrated.has('power'),'migration preserves saved legend choices');
  migrated.delete('temp');
  assert.ok(saveSelection('game',migrated,available));
  assert.equal(loadSelection('game',available).has('temp'),false,'a later user opt-out is preserved');
}

async function resetSettings(){
  const{SettingsPanel}=await import(url('settings-panel.js'));
  const{DEFAULT_SETTINGS}=await import(url('config.js'));
  const nodes={resetSettings:{disabled:false},themeToggle:{disabled:false}};globalThis.document={getElementById:id=>nodes[id]};
  const store=new Map();globalThis.localStorage={setItem:(k,v)=>store.set(k,v),getItem:k=>store.get(k)??null};
  const panel=Object.create(SettingsPanel.prototype),calls=[],defaults={...DEFAULT_SETTINGS,capacityAh:6.23};
  let filled;
  Object.assign(panel,{ready:true,form:{elements:[{disabled:false}]},fastButton:{},recording:{},powerDisplay:{},fastValue:true,powerDisplayValue:true,recordingValue:false,
    askChange:async()=>true,flush:async()=>true,fill:value=>{filled=value;},onSaved:()=>{},onResetUi:()=>calls.push(['theme']),setStatus:()=>{},
    updateFast(v){if(typeof v==='boolean')this.fastValue=v;},updatePowerDisplay(v){this.powerDisplayValue=v;},updateRecording(v){this.recordingValue=v;},
    api:async(action,...args)=>{calls.push([action,...args]);if(action==='reset_settings')return{settings:defaults};if(action==='set_fast')return{fastEnabled:false,settings:defaults};if(action==='set_power_display')return{powerDisplayEnabled:false,settings:defaults};if(action==='set_recording')return{recordingEnabled:true,settings:defaults};throw Error(action);}
  });
  assert.equal(await panel.resetDefaults(),true);
  assert.deepEqual(filled,defaults,'uses device-supplied defaults');
  assert.deepEqual(calls.map(([action])=>action),['reset_settings','set_fast','set_power_display','set_recording','theme']);
  assert.equal(panel.resetBusy,false);assert.equal(panel.resetPromise,null);
  calls.length=0;panel.askChange=async()=>false;assert.equal(await panel.resetDefaults(),false);assert.equal(calls.length,0,'cancelling does not modify settings');
}

async function gameToggleAndMetrics(){
  const{SettingsPanel}=await import(url('settings-panel.js'));
  const panel=Object.create(SettingsPanel.prototype),calls=[];
  Object.assign(panel,{ready:true,recordingValue:false,fastValue:false,fastBusy:false,fastButton:{},panel:{querySelector:()=>({classList:{toggle(){}}})},setStatus(message){if(message)throw Error(message);},flush:async()=>true,onSaved(){},askChange(){throw Error('Game toggle must not request confirmation');},api:async(action,value)=>{calls.push([action,value]);return{fastEnabled:!!value,settings:{}};}});
  panel.updateFast();assert.equal(panel.fastButton.disabled,false,'game toggle stays available while ordinary recording is off');
  await panel.toggleFast();assert.equal(panel.fastValue,true);await panel.toggleFast();assert.equal(panel.fastValue,false);
  assert.deepEqual(calls,[['set_fast',1],['set_fast',0]]);assert.equal(panel.fastBusy,false);

  const{createGameMetricsPage,gameMetricSelection}=await import(url('game-metrics.js'));
  let state={battery:2,performance:33,taskFpsCallback:true};
  const metricCalls=[],buttons=[0,1].map(value=>({value,setAttribute(name,v){this[name]=v;}}));
  const input={dataset:{gameMetric:'performance'},value:32};
  const nodes={gameMetricsPage:{hidden:true},gameMetricsStatus:{},gameMetricsControls:{querySelectorAll:selector=>selector==='[data-game-metric]'?[input]:buttons}};
  globalThis.document={getElementById:id=>nodes[id]};
  const page=createGameMetricsPage(async(action,...args)=>{
    metricCalls.push([action,...args]);
    if(action==='set_game_metrics')state={battery:args[0],performance:args[1],taskFpsCallback:args.length===3?!!args[2]:state.taskFpsCallback};
    return state;
  });
  const settled=()=>new Promise(resolve=>setImmediate(resolve));
  page.open();await settled();
  assert.ok(input.checked&&buttons[1].disabled);
  input.checked=false;input.onchange();await settled();
  assert.ok(!buttons[1].disabled&&buttons[1]['aria-pressed']==='true');
  buttons[0].onclick();await settled();
  assert.deepEqual(metricCalls,[['game_metrics'],['set_game_metrics',2,1],['set_game_metrics',2,1,0]]);
  const withEstimate=gameMetricSelection('battery',2,64,true);
  assert.equal(withEstimate&73,73);
  assert.equal(gameMetricSelection('battery',withEstimate,8,false)&64,0);
  page.close();assert.ok(!page.active);
}

async function keypadKeyboard(){
  const{SettingsPanel}=await import(url('settings-panel.js'));
  const digit={dataset:{key:'3'}},calls=[],nodes=new Map();
  let keydown;
  const keypad={querySelectorAll:()=>[digit],addEventListener(type,handler){if(type==='keydown')keydown=handler;}};
  const control={type:'checkbox',addEventListener(){}};
  nodes.set('settingsKeypad',keypad);
  nodes.set('settingsForm',{elements:{namedItem:()=>control},addEventListener(){}});
  globalThis.document={getElementById(id){if(!nodes.has(id))nodes.set(id,{id,querySelector:()=>({}),addEventListener(){}});return nodes.get(id);}};
  const panel=new SettingsPanel();
  panel.dismissEditor=()=>calls.push('cancel');panel.commitEditor=()=>calls.push('apply');panel.press=key=>calls.push(key);
  const press=(key,target)=>{let prevented=false;keydown({key,target,preventDefault(){prevented=true;}});if(key==='Enter'&&!prevented)target.onclick?.();};
  press('Enter',nodes.get('keypadCancel'));press('Enter',digit);press('7',digit);press('Enter',nodes.get('keypadApply'));
  assert.deepEqual(calls,['cancel','3','7','apply']);
}

runCases([samplingSettings,recordingControl,restoreOneField,selectionPreferences,resetSettings,gameToggleAndMetrics,keypadKeyboard])
  .then(()=>console.log('Settings: intervals, confirmation, recording control, reset, saved selections and keypad passed'))
  .catch(error=>{console.error(error);process.exitCode=1;});
