const path=require('node:path'),assert=require('node:assert/strict');
const{pathToFileURL}=require('node:url');
const{runCases,recordDom}=require('./helpers.cjs');

const webroot=path.join(__dirname,'../src/main/assets/webroot');
const url=name=>pathToFileURL(path.join(webroot,name)).href;

async function batteryExplanationAndCompensation(){
  const{BatteryInfoPanel,isBatteryUncompensated,isUncompensatedFccLimited,selectCoefficientRow,validCoefficientRows}=await import(url('battery-info.js'));
  const scroller={scrollTop:137};
  let shown=false,focusOptions=null;
  const explanation={open:false,showModal(){shown=true;this.open=true;},focus(options){focusOptions=options;}};
  const panel=Object.create(BatteryInfoPanel.prototype);
  panel.active=true;panel.explanation=explanation;panel.panel={querySelector:selector=>selector==='.page-scroll'?scroller:null};
  panel.setExplanationPage=()=>{};
  globalThis.history={state:{explanationPage:0}};
  globalThis.requestAnimationFrame=callback=>callback();

  panel.showExplanation(false);
  assert.ok(shown);
  assert.deepEqual(focusOptions,{preventScroll:true});
  assert.equal(scroller.scrollTop,137,'opening explanation preserves underlying page scroll');

  const subThreeRows=validCoefficientRows([{cutoffMv:3000,fccOffset:800,sohOffset:3},{cutoffMv:2850,fccOffset:400,sohOffset:2}]);
  assert.equal(selectCoefficientRow(subThreeRows,2900)?.cutoffMv,2850);
  assert.equal(selectCoefficientRow(subThreeRows,2800),null);
  assert.equal(selectCoefficientRow(validCoefficientRows([{cutoffMv:0,fccOffset:0,sohOffset:0}]),3000),null);
  assert.equal(isBatteryUncompensated({cutoffMv:2900,coefficients:subThreeRows}),false);
  assert.equal(isBatteryUncompensated({cutoffMv:3000,coefficients:[{cutoffMv:3100,fccOffset:600,sohOffset:4}]}),true);
  assert.equal(isBatteryUncompensated({cutoffMv:3150,coefficients:[]}),false);

  const dom=recordDom();globalThis.document=dom.document;
  const makeInfoPanel=()=>{
    const fields=new Map(),labels=new Map();
    for(const key of ['voltage','batteryCurrent','batteryPower','chargingProtocol','usbInputVoltage','targetInputCurrent','temperature','rm','cycles','fcc','rawFcc','soh','rawSoh','qmax','cutoffMv','floatVoltageMv','designCapacity','serial','manufactureDate','batteryType']){
      fields.set(key,dom.document.createElement('strong'));
    }
    for(const key of ['rm','voltage','batteryCurrent','targetInputCurrent','temperature'])labels.set(key,{textContent:''});
    const p=Object.create(BatteryInfoPanel.prototype);
    p.active=true;p.info=null;
    p.panel={hidden:false,querySelector(sel){
      const m=sel.match(/^\[data-info="(.+)"\]$/);if(m)return fields.get(m[1]);
      const l=sel.match(/^\[data-info-label=(.+)\]$/);if(l)return labels.get(l[1]);
      return null;
    }};
    return{p,fields};
  };

  // Sub-3V tier active: highlights matched row and uses rawFcc as reference.
  {
    const{p,fields}=makeInfoPanel();
    p.panel.hidden=true;
    p.update=function(packet){
      assert.equal(this.panel.hidden,true,'the first packet fills the page before it is shown');
      BatteryInfoPanel.prototype.update.call(this,packet);
    };
    p.open({status:{reading:{voltage:4220}},batteryInfo:{cycles:100,qmax:6200,fcc:6100,rawFcc:5712,soh:99,rawSoh:97.06,cutoffMv:2900,floatVoltageMv:4430,designCapacity:6500,noCompensation:false,coefficients:subThreeRows}});
    assert.equal(p.panel.hidden,false);
    assert.equal(fields.get('voltage').textContent,'4.220 V');
    assert.equal(fields.get('floatVoltageMv').textContent,'4,430 mV');
    assert.equal(fields.get('rawFcc').classList.contains('battery-near-actual'),true);
    assert.equal(fields.get('fcc').classList.contains('battery-near-actual'),false);
    assert.equal(fields.get('qmax').classList.contains('battery-near-actual'),false);
    const rendered=dom.get('batteryCoefficientRows').children;
    assert.equal(rendered.length,2);
    assert.equal(rendered[0].className,'current-coefficient');
    assert.equal(rendered[1].className,'');
    const reading={cellCount:2,voltage:4100,current:1000,displayCurrent:2000};
    BatteryInfoPanel.prototype.update.call(p,{status:{reading}});
    assert.equal(fields.get('batteryCurrent').textContent,'2.00 A');
    BatteryInfoPanel.prototype.update.call(p,{status:{reading:{...reading,displayCurrent:1000}}});
    assert.equal(fields.get('batteryCurrent').textContent,'1.00 A');
    assert.equal(fields.get('batteryPower').textContent,'8.20W');
  }

  // Below device minimum tier: uncompensated, no row highlighted.
  {
    const{p,fields}=makeInfoPanel();
    p.update({status:{reading:{}},batteryInfo:{cycles:100,qmax:6200,fcc:6100,rawFcc:null,soh:100,rawSoh:null,cutoffMv:3000,designCapacity:6500,noCompensation:true,coefficients:[{cutoffMv:3100,fccOffset:600,sohOffset:4}]}});
    assert.equal(fields.get('rawFcc').textContent,'——');
    assert.equal(fields.get('rawSoh').textContent,'——');
    assert.equal(fields.get('fcc').classList.contains('battery-near-actual'),true);
    assert.equal(fields.get('rawFcc').classList.contains('battery-near-actual'),false);
    assert.equal(dom.get('batteryCoefficientRows').children[0].className,'');
  }

  // Uncompensated cap heuristic when 200 mAh floor is unconfirmed vs confirmed.
  {
    const{p,fields}=makeInfoPanel();
    const limitedInfo={cycles:526,qmax:6002,fcc:5728,rawFcc:null,soh:99,rawSoh:null,cutoffMv:2850,designCapacity:6500,noCompensation:true,compensationFloorConfirmed:false,coefficients:[{cutoffMv:3000,fccOffset:800,sohOffset:3}]};
    assert.equal(isUncompensatedFccLimited(limitedInfo),true);
    p.update({status:{reading:{}},batteryInfo:limitedInfo});
    assert.equal(fields.get('fcc').textContent,'＞5,728 mAh');
    assert.equal(isUncompensatedFccLimited({...limitedInfo,compensationFloorConfirmed:true}),false);
    assert.equal(isUncompensatedFccLimited({...limitedInfo,fcc:5695}),false);
  }

  // Empty table leaves the raw capacity unknown.
  {
    const{p,fields}=makeInfoPanel();
    p.update({status:{reading:{}},batteryInfo:{cycles:100,qmax:6200,fcc:6100,rawFcc:null,soh:98,rawSoh:null,cutoffMv:3150,designCapacity:6500,noCompensation:false,coefficients:[]}});
    assert.equal(fields.get('rawFcc').textContent,'—');
    assert.equal(fields.get('fcc').classList.contains('battery-near-actual'),false);
  }
}

async function batteryHistoryAndTrend(){
  const{batteryHistoryFields,batteryHistoryDate,BatteryHistoryPanel,healthMetrics,healthScale,loadHealthTrend}=await import(url('battery-history.js'));
  const saved={qmax:6200,designCapacity:6500,fcc:6100,rawFcc:5800,soh:99,rawSoh:94.5,cutoffMv:3150,nearActual:['qmax','rawFcc','rawSoh'],noCompensation:false};
  const a=batteryHistoryFields(saved);
  assert.equal(a.referenceKey,'rawFcc');
  assert.doesNotMatch(a.values.fcc,/%/);assert.match(a.values.rawFcc,/ \(.+%\)$/);
  const b=batteryHistoryFields({...saved,noCompensation:true,nearActual:['fcc','qmax']});
  assert.equal(b.referenceKey,'fcc');assert.equal(b.values.rawFcc,'——');assert.equal(b.values.rawSoh,'——');assert.match(b.values.fcc,/ \(.+%\)$/);
  const bounded=batteryHistoryFields({...saved,rawFcc:null,rawFccAbove:5900,nearActual:['qmax']});
  assert.equal(bounded.values.rawFcc,'＞5,900 mAh');assert.equal(bounded.referenceKey,'rawFcc');
  assert.equal(batteryHistoryFields(null).values.fcc,'—');
  assert.equal(batteryHistoryFields({floatVoltageMaxMv:4450}).values.floatVoltageMv,'4,450 mV');
  assert.equal(batteryHistoryFields({floatVoltageMv:4430,floatVoltageMaxMv:4450}).values.floatVoltageMv,'4,430 mV');
  assert.equal(batteryHistoryFields({tailRm:6040}).values.tailRm,'6,040 mAh');
  assert.equal(batteryHistoryDate(new Date(2026,10,1,12,34).getTime(),true),'2026/11/01');

  // Health trend scale invariants & paged loading.
  const flat=healthScale([6000,6000,null]);assert.ok(flat.base<6000&&flat.full>6000&&flat.base>0);
  const wide=healthScale([400,550]);assert.ok(wide.base<=400&&wide.full>=550);
  const zero=healthScale([0],10);assert.ok(zero.base===0&&zero.full>0);
  let trendCalls=0;
  const trendApi=async(action,after,through)=>{
    assert.equal(action,'battery_history_trend');trendCalls++;
    if(!after)return{through:9,items:[{id:1,wall:20}],nextAfter:1};
    assert.equal(through,9);return{through:9,items:[{id:9,wall:10}],nextAfter:null};
  };
  const loaded=await loadHealthTrend(trendApi,()=>false,trendApi('battery_history_trend',0,0));
  assert.equal(trendCalls,2);assert.deepEqual(loaded.map(i=>i.id),[9,1]);
  assert.equal(await loadHealthTrend(async()=>({items:[]}),()=>true),null);

  // Delete, stale-navigation invalidation, manual record confirmation & in-flight deduplication.
  let closed=false,reloaded=false;
  const panel=Object.assign(Object.create(BatteryHistoryPanel.prototype),{deleteId:12,token:1,active:true,deleting:false,items:new Map([[12,{}]]),snapshots:new Map([[12,saved]]),before:20,latest:41,loaded:true,deleteApply:{},deleteCancel:{},deleteDialog:{close(){closed=true;}},rows:{replaceChildren(){}},scroller:{scrollTop:50},api:async(action,id)=>{assert.equal(action,'battery_history_delete');assert.equal(id,12);},load:async function(){assert.equal(this.before,0);assert.equal(this.items.size,0);reloaded=true;}});
  await panel.remove();assert.ok(closed&&reloaded);assert.equal(panel.snapshots.has(12),false);assert.equal(panel.deleting,false);assert.equal(panel.deleteApply.disabled,false);
  panel.deleteId=13;panel.snapshots.set(13,saved);panel.api=async()=>{panel.token++;};reloaded=false;await panel.remove();assert.equal(panel.listDirty,true);assert.equal(reloaded,false);assert.equal(panel.snapshots.has(13),false);
  let returned=false;panel.state={page:'battery-history-detail',id:14};panel.deleteId=14;panel.detailDelete={disabled:false};panel.api=async()=>{};panel.back=()=>{returned=true;};await panel.remove();assert.ok(returned);assert.equal(panel.detailDelete.disabled,true);assert.equal(reloaded,false);assert.equal(panel.listDirty,true);

  let finish,calls=0;
  Object.assign(panel,{state:{page:'battery-history'},active:true,deleting:false,recordButton:{},status:{textContent:''},api:async action=>{assert.equal(action,'battery_history_record');calls++;await new Promise(resolve=>{finish=resolve;});},load:async function(){assert.equal(this.before,0);assert.equal(this.items.size,0);this.status.textContent='';reloaded=true;}});
  let prompts=0;panel.recordDialog={open:false,showModal(){this.open=true;prompts++;},close(){this.open=false;}};panel.recordCancel={focus(){}};
  panel.askRecord();panel.askRecord();assert.equal(prompts,1);assert.equal(calls,0,'opening confirmation never records data');
  panel.recordDialog.close();assert.equal(calls,0);
  panel.state={page:'battery-history-detail'};panel.askRecord();assert.equal(prompts,1,'cannot prompt from a stale history page');panel.state={page:'battery-history'};
  reloaded=false;const saving=panel.record();await panel.record();assert.equal(calls,1);assert.equal(panel.recordButton.disabled,true);finish();await saving;
  assert.ok(reloaded);assert.equal(panel.recordButton.disabled,false);
  panel.api=async()=>{throw Error('读取失败');};await panel.record();assert.equal(panel.saving,false);assert.equal(panel.recordButton.disabled,false);
  panel.api=async()=>{panel.active=false;panel.token++;};reloaded=false;await panel.record();assert.equal(reloaded,false);assert.equal(panel.listDirty,true);

  // Trend chart RM bridging, CSV export, and cursor paging with concurrent head refresh.
  const dom=recordDom();globalThis.document=dom.document;globalThis.window={addEventListener(){}};globalThis.ResizeObserver=class{observe(){}};
  const plot=dom.get('batteryTrendPlot');plot.after=()=>{};plot.getContext=()=>({});
  const trend=new BatteryHistoryPanel(async action=>{
    assert.equal(action,'battery_history_trend');return{through:3,items:[
      {id:1,wall:1000,cycles:10,qmax:6200,fcc:5800,tailRm:6040},
      {id:2,wall:2000,cycles:11,qmax:6200,fcc:null,fccAbove:5900},
      {id:3,wall:3000,cycles:12,qmax:6200,fcc:null,tailRm:6075}
    ]};
  });
  trend.active=true;await trend.openTrend();
  const rowsWithBounds=trend.trendChart.points;
  assert.deepEqual(rowsWithBounds.map(row=>row.slice(3)),[[5800,false,6040],[5900,true,null],[null,false,6075]]);
  const rmMetric=healthMetrics.find(metric=>metric.key==='tailRm');
  trend.trendChart.window=[600,1400];
  assert.deepEqual(trend.trendChart.signalWindow(rmMetric,[rowsWithBounds[1]]),[rowsWithBounds[0],rowsWithBounds[2]],'RM endpoints connect across missing interval');
  assert.deepEqual(trend.trendChart.signalWindow(healthMetrics.find(metric=>metric.key==='fcc'),[rowsWithBounds[1]]),[rowsWithBounds[1]]);
  const exportRows=[];for await(const row of trend.trendCsv())exportRows.push(row);
  assert.deepEqual(exportRows.slice(1).map(row=>row[3]),[5800,'＞5900',null]);
  assert.deepEqual(exportRows.slice(1).map(row=>row[4]),[6040,null,6075]);

  const rows=dom.get('batteryHistoryRows');rows.prepend=(...nodes)=>{const first=rows.firstChild;for(const node of nodes)rows.insertBefore(node,first);};
  const entries=[1,2,3,4];let completeOlder;
  const browsing=Object.assign(Object.create(BatteryHistoryPanel.prototype),{
    token:1,active:true,state:{page:'battery-history'},items:new Map(),rows,before:0,latest:0,
    more:{},status:{},scroller:{scrollTop:0},
    async api(action,cursor,newer){
      assert.equal(action,'battery_history');
      const ids=newer?entries.filter(id=>id>cursor):entries.filter(id=>cursor===0||id<cursor).reverse();
      if(!newer&&cursor)await new Promise(resolve=>{completeOlder=resolve;});
      return{items:ids.slice(0,2).map(id=>({id,completed_wall:Date.now(),cycles:id})),more:ids.length>2};
    }
  });
  await browsing.load();const older=browsing.load();entries.push(5,6);await browsing.refreshHead();completeOlder();await older;
  assert.deepEqual(rows.children.map(node=>node.dataset.historyId),[6,5,4,3,2,1]);
  assert.equal(browsing.more.hidden,true);assert.equal(browsing.latest,6);
}

runCases([batteryExplanationAndCompensation,batteryHistoryAndTrend])
  .then(()=>console.log('Battery info & history: explanation focus/scroll, compensation rules, snapshots, trends and paging passed'))
  .catch(error=>{console.error(error);process.exitCode=1;});
