const path=require('node:path'),assert=require('node:assert/strict');
const{pathToFileURL}=require('node:url');
const{runCases}=require('./helpers.cjs');

const webroot=path.join(__dirname,'../src/main/assets/webroot');
const url=name=>pathToFileURL(path.join(webroot,name)).href;

async function scales(){
  globalThis.document={documentElement:{dataset:{}}};
  const{Chart,series,seriesFor,signalScale,setChartSettings,plotPoints,plotAxisMinimum,gameSampleText,chartRangeGrowth}=await import(url('chart.js'));
  const{remainingMeanVoltage,gameEnergyDisabled}=await import(url('estimate.js'));

  const signedScale={base:0,full:20,min:-15};
  for(const kind of ['charge','discharge']){
    assert.equal(plotAxisMinimum(kind,[signedScale],false),0);
    assert.ok(plotAxisMinimum(kind,[signedScale],true)<0);
  }

  const energy=series.find(s=>s.key==='energy');
  const samples=[[0,5000,90,null,4000,3,0,30000],[30000,1000,20,null,3000,2,0,30000]];
  const energyRows=plotPoints(samples,'discharge');
  const highCapacityRows=plotPoints(samples,'discharge',2,false,true);
  for(const [i,sample] of samples.entries()){
    assert.equal(energyRows[i][11],sample[1]*remainingMeanVoltage(sample[4])/1000);
    assert.equal(highCapacityRows[i][11],sample[1]*remainingMeanVoltage(sample[4],true)/1000);
    assert.ok(highCapacityRows[i][11]<energyRows[i][11]);
  }
  assert.equal(plotPoints([[0,5000,90,null,null,3,0,30000]],'discharge')[0][11],null);

  const chargingRows=[
    [0,5000,90,null,4000,-12,0,3000,null,null,30,null,1],
    [3000,5001,90,null,4000,2,0,3000,null,null,30,null,1],
    [6000,4999,90,null,4000,2,0,3000,null,null,30,null,0]
  ];
  const gameEnergy=plotPoints(chargingRows,'discharge',2,true);
  assert.equal(gameEnergy[0][11],null);assert.equal(gameEnergy[1][11],null);assert.ok(gameEnergy[2][11]>0);
  const masked=[...chargingRows[2]];masked[6]=gameEnergyDisabled;
  assert.equal(plotPoints([masked],'discharge',2,true)[0][11],null);
  assert.equal(chargingRows[2][11],null,'derived energy never mutates stored samples');

  const observedEnergy=energyRows.map(p=>p[11]);
  setChartSettings({energyWh:null});assert.equal(signalScale(energy,observedEnergy,'discharge').full,Math.max(...observedEnergy));
  setChartSettings({energyWh:25.34});assert.equal(signalScale(energy,[18.16],'discharge').full,25.34);
  setChartSettings({energyWh:15,capacityAh:5,capacityAuto:false});
  const energyScale=signalScale(energy,[18.16],'discharge');assert.equal(energyScale.full,18.16);assert.equal(signalScale(energy,[10],'discharge',false,energyScale).full,18.16);
  assert.equal(signalScale(series.find(s=>s.key==='rm'),[5230],'discharge').full,5230);

  const growthChart={signals:()=>seriesFor('discharge'),scaleFor:signal=>signalScale(signal,signal.key==='rm'?[5237]:[21.375],'discharge')};
  assert.deepEqual(chartRangeGrowth(growthChart,{capacityAh:5,energyWh:19}),[524,2138]);
  assert.deepEqual(chartRangeGrowth(growthChart,{capacityAh:5,energyWh:19,manualChartRanges:1}),[0,2138]);
  assert.deepEqual(chartRangeGrowth(growthChart,{capacityAh:5,energyWh:19,manualChartRanges:2}),[524,0]);
  assert.deepEqual(chartRangeGrowth(growthChart,{capacityAh:5.24,energyWh:21.38}),[0,0]);
  growthChart.signals=()=>seriesFor('charge');
  assert.deepEqual(chartRangeGrowth(growthChart,{capacityAh:5,energyWh:null}),[524,0]);

  setChartSettings({});
  const current=series.find(s=>s.key==='current'),power=series.find(s=>s.key==='power');
  const next=(s,values,previous,kind='charge',fast=false)=>signalScale(s,values,kind,fast,previous);

  // Opening a complete record and growing its peak live must select identical tiers and never shrink.
  for(const [signal,increment,count] of [[current,137,200],[power,.731,200]]){
    let live=null;
    for(let i=0;i<count;i++){
      const peak=i*increment;live=next(signal,[peak],live);
      assert.equal(live.full,next(signal,[peak]).full,signal.key+' first/live mismatch at '+peak);
    }
    assert.equal(next(signal,[1],live).full,live.full,'scale must not shrink on lower samples');
  }
  const negative=next(current,[-11000],next(current,[-10000]));
  assert.ok(negative.full>=11000&&negative.min===-11000);
  let ordinary=next(power,[6.19],null,'discharge');
  ordinary=next(power,[100,-1],ordinary,'discharge');assert.equal(ordinary.min,0,'ordinary discharge ignores out-of-range/negative spikes');
  assert.equal(next(power,[null,NaN,-1,16],null,'discharge').full,1);
  const chargingGame=next(power,[-35,4],null,'discharge',true);assert.equal(chargingGame.full,50);assert.equal(chargingGame.min,-35);
  assert.equal(next(power,[35],null,'charge',false).full,100);
  assert.equal(next(current,[3500],null,'charge',false).full,10000);
  assert.equal(next(current,[3500],null,'discharge',true).full,5000);

  // Single-/dual-cell current basis and non-mutating plotting.
  const oneCell=Chart.prototype.scaleFor.call({cellCount:1,kind:'charge',fast:false,ranges:{current:[0,1000]},points:[],scaleCache:new Map()},current);
  const twoCell=Chart.prototype.scaleFor.call({cellCount:2,kind:'charge',fast:false,ranges:{current:[0,1000]},points:[],scaleCache:new Map()},current);
  assert.equal(twoCell.full,oneCell.full*2);
  const points=[[0,5000,50,5000,4000,50,0,null,4000,4000,30]];
  const copy=JSON.stringify(points);assert.equal(plotPoints(points,'charge',2)[0][3],10000);assert.equal(JSON.stringify(points),copy);
  const{unscaledCurrent}=await import(url('record-display.js'));
  const undoubled=[...points[0]];undoubled[6]=unscaledCurrent;
  assert.deepEqual(plotPoints([...points,undoubled],'charge',2).map(p=>p[3]),[10000,5000]);
  assert.deepEqual(plotPoints([...points,undoubled],'discharge',2,true).map(p=>p[3]),[-10000,-5000]);
  const rawRange=Chart.prototype.scaleFor.call({cellCount:2,kind:'charge',fast:false,ranges:{displayCurrent:[0,1000]},points:[],scaleCache:new Map()},current);
  assert.equal(rawRange.full,oneCell.full);

  assert.ok(seriesFor('discharge',2,true).some(s=>s.key==='current'));
  assert.ok(!seriesFor('discharge',2,false).some(s=>s.key==='current'));
  const ram=seriesFor('discharge',2,false).find(s=>s.key==='ram');assert.ok(ram);
  assert.ok(!seriesFor('charge',2,false).some(s=>s.key==='ram'));
  assert.ok(!seriesFor('discharge',2,true).some(s=>s.key==='ram'),'game RAM stays in performance chart');
  const ramChart={ranges:{ram:[5,7],ramTotal:[12,12]},points:[],scaleCache:new Map()};
  assert.equal(Chart.prototype.scaleFor.call(ramChart,ram).full,12,'full-record total fixes RAM scale while zooming');
  ramChart.ranges={};ramChart.points=[Array(16).fill(null)];ramChart.points[0][ram.index]=6;ramChart.points[0][ram.index+1]=12;
  assert.equal(Chart.prototype.scaleFor.call(ramChart,ram).full,12,'raw live samples retain total');

  const gameRows=[[0,5000,80,5000,4000,-40,0,3000,null,null,30,null,1],[3000,4999,80,-1000,4000,8,0,3000,null,null,30,null,0]];
  for(const cells of [1,2]){
    const plotted=plotPoints(gameRows,'discharge',cells,true),factor=cells===2?2:1;
    assert.equal(plotted[0][3],-5000*factor);assert.equal(plotted[1][3],1000*factor);
    assert.equal(gameRows[0][3],5000,'plotting never mutates stored charging-positive current');
    assert.equal(gameSampleText(plotted[0][3],'current',0),'+'+(5000*factor));assert.equal(gameSampleText(plotted[0][5],'power'),'+40.00');
    assert.equal(gameSampleText(plotted[1][3],'current',0),'−'+1000*factor);assert.equal(gameSampleText(plotted[1][5],'power'),'−8.00');
  }

  const shortIntervals=[null,9999,10000,19999,20000].map((dt,i)=>[i,5000,50,null,4000,2,0,dt]);
  assert.deepEqual(plotPoints(shortIntervals,'discharge',2,false).map(row=>row[0]),[0,4]);
  assert.equal(plotPoints(shortIntervals,'discharge',2,true).length,5);
  assert.equal(plotPoints(shortIntervals,'charge',2,false).length,5);
}

async function chartTimes(){
  const{Chart,timeLabel,systemTimeLabel,sampleSystemWall,chartSystemWall,wallTimeTicks,elapsedTimeTicks,elapsedMinuteLabel,timeAxisLabels}=await import(url('chart.js'));
  const start=new Date(2026,10,2,23,59,30).getTime(),row=Array(14).fill(null);row[0]=60000;row[6]=0;row[13]=start+3600000;
  assert.equal(systemTimeLabel(start+60000),'00:00');assert.equal(systemTimeLabel(null),'—');
  assert.equal(systemTimeLabel(new Date(2026,7,3,10,4,5,789).getTime(),true,false,false),'08/03 10:04:05');
  assert.equal(timeLabel(65700),'1:05.7');assert.equal(timeLabel(65700,false),'1:05');
  assert.equal(elapsedMinuteLabel(59000),'0:00');assert.equal(elapsedMinuteLabel(27*3600000),'27:00');
  for(const minutes of [25,120,1440]){
    const grid=elapsedTimeTicks([3*60000,(minutes+3)*60000],360);
    assert.ok(grid.length>=3&&grid.length<=6);
    assert.ok(grid.every(t=>t.x%(5*60000)===0&&t.x>3*60000&&t.x<(minutes+3)*60000));
  }
  assert.deepEqual(elapsedTimeTicks([1000,59000],360),[]);

  const measure=text=>text.length*6;
  const crowded=timeAxisLabels('10:03','11:01',[{x:100,text:'10:15'},{x:343,text:'11:00'}],360,8,measure);
  assert.ok(crowded.some(t=>t.text==='11:00'&&t.dy<0),'nearby round tick staggers onto upper row');
  assert.ok(crowded.at(-1).dy>0&&crowded.at(-1).align==='right','end label staggers onto lower row');
  const sparse=timeAxisLabels('0:00','1:25',[{x:180,text:'0:30'}],360,8,measure);
  assert.ok(sparse.every(t=>t.dy===0),'non-overlapping ticks stay on one row');

  assert.equal(sampleSystemWall(row,'charge'),start+3600000);
  const walls=new Map([[60000,start+120000]]);assert.equal(sampleSystemWall(row,'performance',walls),start+120000);
  assert.equal(sampleSystemWall(row,'performance',new Map()),null,'performance values are never mistaken for timestamps');
  assert.equal(chartSystemWall([row],start,90000),row[13]+30000,'ticks follow saved system clock after clock correction');
  assert.equal(chartSystemWall([[0]],start,60000),start+60000);assert.equal(chartSystemWall([],null,0),null);

  const gridStart=new Date(2026,10,2,10,3).getTime();
  assert.deepEqual(wallTimeTicks([],gridStart,[0,60000],360),[]);
  for(const minutes of [25,120,1440]){
    const grid=wallTimeTicks([],gridStart,[0,minutes*60000],360);
    assert.ok(grid.length>=3&&grid.length<=6);
    assert.ok(grid.every((t,i)=>!i||(t.x-grid[i-1].x)*360/(minutes*60000)>=45));
  }
  const initial=Array(14).fill(null);initial[0]=0;initial[13]=gridStart;
  const changed=Array(14).fill(null);changed[0]=30*60000;changed[13]=gridStart+90*60000;
  const shifted=wallTimeTicks([initial,changed],gridStart,[0,60*60000],360);
  assert.ok(shifted.some(t=>t.x<changed[0]&&t.wall===gridStart+t.x));
  assert.ok(shifted.some(t=>t.x>=changed[0]&&t.wall===changed[13]+t.x-changed[0]));
  const performancePoints=[initial,changed].map(point=>{const p=[...point];p[13]=999;return p;});
  const performanceWalls=new Map([[0,initial[13]],[changed[0],changed[13]]]);
  assert.deepEqual(wallTimeTicks(performancePoints,gridStart,[0,60*60000],360,'performance',performanceWalls),shifted);
  assert.equal(chartSystemWall(performancePoints,gridStart,45*60000,'performance',new Map()),gridStart+45*60000);

  const chart=Object.assign(Object.create(Chart.prototype),{points:[row],window:[0,120000],left:0,right:0,width:120,kind:'charge',startWall:start,tooltip:{},markerLine:{style:{}},positionTooltip(){},enabled:new Set(),signals:()=>[],cellCount:1,
    draw(){throw Error('Moving an inspection marker must not redraw the plot');}});
  Chart.prototype.inspect.call(chart,60,0,true);
  assert.ok(chart.tooltip.textContent.startsWith('时间  '+systemTimeLabel(row[13],true)+'\n计时  1:00.0\n'));
  const subSecondRow=[...row];subSecondRow[0]=65700;subSecondRow[13]=new Date(2026,7,3,10,4,5,789).getTime();
  const dischargeChart=Object.assign(Object.create(Chart.prototype),{points:[subSecondRow],window:[0,120000],left:0,right:0,width:120,kind:'discharge',fast:false,startWall:start,tooltip:{},markerLine:{style:{}},positionTooltip(){},enabled:new Set(),signals:()=>[],cellCount:1,
    draw(){throw Error('Moving an inspection marker must not redraw the plot');}});
  Chart.prototype.inspect.call(dischargeChart,65.7,0,true);
  assert.ok(dischargeChart.tooltip.textContent.startsWith('时间  08/03 10:04:05\n计时  1:05\n'));
  dischargeChart.fast=true;
  Chart.prototype.inspect.call(dischargeChart,65.7,0,true);
  assert.ok(dischargeChart.tooltip.textContent.startsWith('时间  08/03 10:04:05.7\n计时  1:05.7\n'));
  const reads=[];chart.readRawInspection=(from,to,target)=>new Promise(resolve=>reads.push({from,to,target,resolve}));
  chart.inspect(60,0,true);chart.inspect(66,0,true);
  assert.equal(reads.length,1,'dragging coalesces raw sample reads while IPC is busy');
  const flush=()=>new Promise(setImmediate);
  reads[0].resolve(row);await flush();
  assert.equal(reads[1].target,66000);assert.equal(chart.tooltip.textContent,'正在读取采样点…');
  const exact=[...row];exact[0]=65500;exact[13]=new Date(2026,7,3,10,4,5,789).getTime();reads[1].resolve(exact);await flush();
  assert.equal(chart.marker,65500);assert.equal(chart.markerLine.hidden,false);assert.equal(chart.markerLine.style.transform,'translateX(65.5px)');
  chart.clearInspect();assert.equal(chart.markerLine.hidden,true);
}

async function hitGeometry(){
  function context(){
    return{
      transform:2,states:[],lineWidth:1,
      save(){this.states.push([this.transform,this.lineWidth]);},restore(){[this.transform,this.lineWidth]=this.states.pop();},
      setTransform(value){this.transform=value;},setLineDash(){},beginPath(){this.segments=[];},moveTo(x,y){this.last=[x,y];},
      bezierCurveTo(...args){this.segments.push([...this.last,...args]);this.last=args.slice(-2);},
      lineTo(x,y){this.bezierCurveTo(...this.last,x,y,x,y);},
      isPointInStroke(x,y){
        assert.equal(this.transform,1,'hit testing must use CSS pixels at every display density');
        for(const p of this.segments){
          let prev=p.slice(0,2);
          for(let i=1;i<=200;i++){
            const t=i/200,u=1-t,point=[0,1].map(k=>u*u*u*p[k]+3*u*u*t*p[2+k]+3*u*t*t*p[4+k]+t*t*t*p[6+k]);
            const dx=point[0]-prev[0],dy=point[1]-prev[1],length=dx*dx+dy*dy;
            const a=length?Math.max(0,Math.min(1,((x-prev[0])*dx+(y-prev[1])*dy)/length)):0;
            if(Math.hypot(x-prev[0]-a*dx,y-prev[1]-a*dy)<=this.lineWidth/2)return true;
            prev=point;
          }
        }
        return false;
      }
    };
  }
  const{Chart}=await import(url('chart.js'));
  let key='voltage';
  const ctx=context(),chart=Object.assign(Object.create(Chart.prototype),{ctx,kind:'discharge',fast:false,left:0,right:0,width:400,top:0,bottom:200,
    window:[0,400],enabled:{has:signal=>signal===key},signals:()=>[{key,index:1}],scaleFor:()=>({}),pointPixel:row=>row[7]===undefined?row.slice(0,2):[row[0],row[1],row[0]-row[7]]});
  const row=(x,y,quality=0)=>[x,y,null,null,null,null,quality],points=[row(0,0),row(200,200),row(400,0)];
  const hit=(x,y,data=points,visible=data)=>{chart.points=data;return chart.hitCurve(x,y,visible);};
  assert.equal(hit(100,125),true,'point on rendered cubic curve');
  assert.equal(hit(100,40),false,'blank plot area');
  assert.equal(hit(-1,125),false,'outside plot');
  assert.equal(hit(200,200,[row(200,200)]),true,'single sample');
  const missing=[row(0,0),row(200,null),row(400,0)];
  assert.equal(hit(100,0,missing),true,'discharge voltage spans missing values');
  chart.window=[170,230];chart.screenTransitions=[120,280];
  assert.equal(hit(200,0,missing,[missing[1]]),true);
  chart.window=[0,400];chart.screenTransitions=[100,300];chart.screenOffSpans=[[100,300]];
  const offSamples=[row(0,100),row(50,110),row(200,50),row(300,40),row(350,120),row(400,130)];
  offSamples[2][7]=100;offSamples[3][7]=100;
  assert.equal(hit(150,50,offSamples),true);assert.equal(hit(250,45,offSamples),true);
  const anchors=rows=>{
    const result=[];
    const point=(x,y)=>result.push([x,y]);
    chart.traceSignal({moveTo:point,lineTo:point,bezierCurveTo(...args){point(...args.slice(-2));}},
      rows.map(chart.pointPixel),{key:'voltage'},{});
    return result;
  };
  assert.deepEqual(anchors(offSamples).filter(([x])=>x>=100&&x<=300),
    [[100,110],[100,50],[200,50],[300,40]],'adjacent sleep intervals share only the earlier endpoint');
  chart.screenTransitions=null;
  assert.deepEqual(anchors(offSamples).slice(3,6),[[100,50],[200,50],[300,40]],'known sleep spans can supply both boundaries');
  chart.screenOffSpans=[[100,200],[200,300]];
  assert.deepEqual(anchors(offSamples).filter(([x])=>x===200),[[200,50]],'touching sleep spans keep one shared boundary');
  chart.screenOffSpans=[[100,300]];
  const spillover=[row(0,100),row(105,110),row(205,50),row(300,40),row(350,120)];
  spillover[1][7]=30;spillover[2][7]=100;spillover[3][7]=95;
  assert.equal(hit(155,50,spillover),true);
  assert.deepEqual(anchors(spillover).filter(([x])=>x>100&&x<300),[[205,50]],'a mostly earlier reading must not add an anchor inside the sleep interval');
  const lateWake=[row(0,100),row(305,40),row(350,120),row(400,130)];
  lateWake[1][7]=200;
  const lateWakeAnchors=anchors(lateWake);
  assert.ok(lateWakeAnchors.some(([x,y])=>x===300&&y===40),'a late wake-up sample can close a sleep interval');
  assert.ok(lateWakeAnchors.some(([x,y])=>x===305&&y===40),'the first screen-on reading retains its timestamp');
  chart.screenTransitions=null;chart.screenOffSpans=[];
  chart.kind='charge';const gap=[row(0,0),row(200,200,1),row(400,0)];
  assert.equal(hit(100,125,gap),false,'charging gaps must not be joined');
  chart.kind='discharge';assert.equal(hit(100,125,gap),true,'ordinary discharge reconnects gaps');
  const reboot=[row(0,0),row(200,200,64|9),row(400,0)];
  assert.equal(hit(100,125,reboot),true,'discharge voltage spans reboot boundaries');
  key='power';reboot[1][7]=80;reboot[2][7]=200;
  assert.equal(hit(100,0,reboot),true);assert.equal(hit(120,100,reboot),true);
  key='rm';
  assert.equal(hit(100,0,missing),false);assert.equal(hit(100,125,reboot),false);assert.equal(hit(200,200,reboot),true);
  assert.equal(ctx.transform,2);assert.equal(ctx.lineWidth,1);assert.equal(ctx.states.length,0);
}

async function interpolationAndTemperature(){
  globalThis.document={documentElement:{dataset:{theme:'light'}}};
  const{plateauAnchors,smoothPath,seriesFor,plotPoints,softenTemperature}=await import(url('chart.js'));
  const raw=[[0,100],[2,100],[3,99],[5,99],[9,98],[16,98],[18,97],[22,97]],original=JSON.stringify(raw);
  const anchors=plateauAnchors(raw);assert.equal(anchors.length,4);assert.deepEqual(anchors[0],raw[0]);assert.deepEqual(anchors.at(-1),raw.at(-1));
  assert.equal(JSON.stringify(raw),original,'raw readings stay unchanged');
  assert.deepEqual(plateauAnchors([[0,90],[5,90],[10,90]]),[[0,90],[10,90]]);
  const reversal=plateauAnchors([[0,90],[2,89],[3,89],[5,90],[9,90],[11,88]]);assert.ok(reversal.some(p=>p[1]===89)&&reversal.some(p=>p[1]===90),'real reversals are retained');
  let start,previous=100,curves=0;
  smoothPath({moveTo(x,y){start=[x,y];},bezierCurveTo(x1,y1,x2,y2,x,y){
    for(let i=1;i<=100;i++){const t=i/100,u=1-t,value=u*u*u*start[1]+3*u*u*t*y1+3*u*t*t*y2+t*t*t*y;assert.ok(value<=previous+1e-9&&value>=97-1e-9,'no wiggles or overshoot');previous=value;}
    start=[x,y];curves++;
  }},raw,true);assert.equal(curves,anchors.length-1);

  assert.ok(seriesFor('discharge',2,true).some(s=>s.key==='temp'),'game chart exposes battery temperature');
  assert.ok(seriesFor('discharge',2,false).some(s=>s.key==='temp'));
  const step=[[0,30],[30,30],[59,30],[60,40],[61,40]];
  assert.deepEqual(softenTemperature(step,.3),step,'temperature step does not bleed into plateau');
  const jitter=[[0,30],[1,30.2],[2,30],[3,30.2],[4,30]];
  const smoothed=softenTemperature(jitter,.3);
  assert.ok(smoothed[1][1]<jitter[1][1]&&smoothed[2][1]>jitter[2][1],'small jitter is dampened');
  assert.equal(jitter[1][1],30.2,'raw readings remain unmutated');
}

async function screenOffProjection(){
  const turn=()=>new Promise(resolve=>setImmediate(resolve));
  const{ScreenOffOverlay}=await import(url('screen-off-overlay.js'));
  const{Chart,setChartSettings}=await import(url('chart.js'));
  let visible=true,draws=0,errors=0;const requests=[];
  const chart={enabled:new Set(),draw:()=>draws++};
  const overlay=new ScreenOffOverlay(chart,(action,id)=>new Promise((resolve,reject)=>requests.push({action,id,resolve,reject})),()=>visible,()=>errors++);
  const record={id:1,kind:'discharge',start_wall:100000,start_elapsed:100,end_elapsed:60100,active:1,fast_seconds:1};
  overlay.update(record,1);assert.equal(requests.length,0);
  chart.enabled.add('screenOff');visible=false;overlay.update(record,1);assert.equal(requests.length,0);
  visible=true;overlay.update(record,1);assert.equal(requests[0].action,'screen_off_spans');
  requests[0].resolve({spans:[[100,300]]});await turn();assert.deepEqual(chart.screenOffSpans,[[100,300]]);assert.equal(draws,1);
  overlay.update({...record,end_elapsed:61100},1);assert.equal(requests.length,1);
  overlay.update({...record,end_elapsed:120100},2);assert.equal(requests.length,2);
  const next={...record,id:2};overlay.update(next,0);assert.equal(requests.length,3);assert.deepEqual(chart.screenOffSpans,[]);
  requests[1].resolve({spans:[[0,90000]]});await turn();assert.deepEqual(chart.screenOffSpans,[],'late previous-record response is discarded');
  visible=false;requests[2].resolve({spans:[[0,1000]]});await turn();assert.equal(draws,1,'no background redraw');
  visible=true;overlay.update(next,0);assert.equal(requests.length,3,'saved foreground result remains cached');
  overlay.update({...next,end_elapsed:120100},1);overlay.close();requests[3].reject(Error('closed'));await turn();assert.equal(errors,0);

  globalThis.document={hidden:false,documentElement:{}};
  globalThis.getComputedStyle=()=>({getPropertyValue:()=>''});
  const rectangles=[],ctx={save(){},restore(){},fillRect(...args){rectangles.push(args);}};
  const fake={kind:'discharge',fast:true,enabled:new Set(['screenOff']),window:[100,300],left:40,screenOffSpans:[[0,150],[200,400],[500,600]]};
  Chart.prototype.drawScreenOff.call(fake,ctx,22,200,400);
  assert.deepEqual(rectangles,[[40,22,100,200],[240,22,200,200]]);
  setChartSettings({screenOnMinutes:2});
  fake.fast=false;fake.window=[60000,180000];fake.screenOffSpans=[[0,119999],[0,120000],[100000,110000],[120000,240001]];
  rectangles.length=0;Chart.prototype.drawScreenOff.call(fake,ctx,22,200,400);assert.deepEqual(rectangles,[[40,22,200,200],[240,22,200,200]]);
  setChartSettings({screenOnMinutes:3});rectangles.length=0;Chart.prototype.drawScreenOff.call(fake,ctx,22,200,400);assert.equal(rectangles.length,0);
  fake.fast=true;Chart.prototype.drawScreenOff.call(fake,ctx,22,200,400);assert.equal(rectangles.length,4);
  const painted=rectangles.length;
  document.hidden=true;Chart.prototype.drawScreenOff.call(fake,ctx,22,200,400);assert.equal(rectangles.length,painted);
  document.hidden=false;fake.kind='charge';Chart.prototype.drawScreenOff.call(fake,ctx,22,200,400);assert.equal(rectangles.length,painted);
}

async function performanceChartAndLifecycle(){
  globalThis.window={};globalThis.document={hidden:false,documentElement:{dataset:{}},getElementById:()=>({})};globalThis.localStorage={getItem:()=>null};
  const{PerformancePanel,PerformanceChart}=await import(url('performance-panel.js'));
  const fake={points:[[0,null,500,0,null,null,1,0,1200,0,2200,0,35]],chart:{maximum:new Map(),frequencyRanges:new Map(),ingest(){}},legend(){}};
  const meta={clusters:[{label:'CPU 0–5',maxMHz:2400},{label:'CPU 6–7',maxMHz:3200}],temperatureIndex:12};
  PerformancePanel.prototype.configure.call(fake,meta);assert.ok(!fake.chart.metrics.some(s=>s.key==='ram'));
  PerformancePanel.prototype.configure.call(fake,{...meta,memoryIndex:13,memoryTotalGB:12});
  const ram=fake.chart.metrics.find(s=>s.key==='ram');assert.ok(ram);
  assert.equal(fake.points[0][ram.index],undefined,'old samples retain missing RAM instead of zero');
  PerformanceChart.prototype.ingest.call({...fake.chart,metrics:[ram]},[[1,...Array(12).fill(null),6.5]]);
  assert.equal(PerformanceChart.prototype.scaleFor.call(fake.chart,ram).full,12,'RAM uses MemTotal, not observed peak');
  globalThis.localStorage={getItem:()=>JSON.stringify(['ram'])};PerformancePanel.prototype.configure.call(fake,{...meta,memoryIndex:13,memoryTotalGB:12});assert.ok(fake.chart.enabled.has('ram'));
  PerformancePanel.prototype.configure.call(fake,{...meta,memoryIndex:13,memoryTotalGB:null});assert.ok(!fake.chart.metrics.some(s=>s.key==='ram'));

  const chart=Object.assign(Object.create(PerformanceChart.prototype),{maximum:new Map(),frequencyRanges:new Map()});
  const oldest=[0,240],latest=[1500,222.3,...Array(8).fill(null),54.2];
  const minPanel={points:[oldest,latest],chart,legend(){}};
  PerformancePanel.prototype.configure.call(minPanel,{});assert.ok(!chart.metrics.some(s=>s.key==='minimumFps'));
  PerformancePanel.prototype.configure.call(minPanel,{minimumFpsIndex:10});
  const fps=chart.metrics.find(s=>s.key==='fps'),minimum=chart.metrics.find(s=>s.key==='minimumFps');
  assert.equal(chart.maximum.get(minimum.key),latest[minimum.index]);
  assert.equal(chart.scaleFor(fps).full,chart.scaleFor(minimum).full);

  const nodes={performanceFollow:{hidden:false,classList:{toggle(){}}},performanceHint:{},performanceLegend:{}};
  globalThis.document={hidden:false,getElementById:id=>nodes[id]};
  let renderEnd;
  const livePanel=Object.assign(Object.create(PerformancePanel.prototype),{
    id:3,token:1,active:true,follow:true,end:5000,cursor:2,interval:1500,points:[[0],[1500]],
    chart:{window:[0,5000],total:5000,metrics:[],set(_points,total){renderEnd=total;}},
    api:async()=>({points:[],active:false,end:5800,cursor:2})
  });
  await livePanel.poll(1);
  assert.equal(renderEnd,5800,'final render includes end after last sample');
  assert.equal(nodes.performanceFollow.hidden,true);
  assert.equal(livePanel.timer,undefined);
}

async function intervalAppsAndDailyUsage(){
  globalThis.document={hidden:false};
  const{IntervalAppDetails}=await import(url('interval-app-details.js'));
  let record={id:3,start_wall:1000,start_elapsed:0,end_elapsed:240000,kind:'discharge',fast_seconds:0},calls=0;
  const disk=new Map(),cache={read:async r=>disk.get(r.id)??null,save:async(r,state)=>disk.set(r.id,{names:[...state.names],cursor:state.cursor,end:state.loadedEnd,complete:state.complete,retryCursor:state.retryCursor,retryAt:state.retryAt}),remove:async id=>disk.delete(id)};
  const chart={recordId:3,marker:120000,tooltip:{textContent:'采样详情',hidden:false},positionTooltip(){}};
  const api=async(action,id,after)=>{calls++;assert.equal(action,'interval_apps');assert.equal(id,3);return after===0?{apps:[[0,null,'none'],[120000,'a','app']],labels:{a:'示例应用'},cursor:120001,more:true}:{apps:[[240000,'b','app']],labels:{b:'另一应用'},cursor:240001,more:false};};
  const helper=new IntervalAppDetails(chart,api,()=>record,cache);
  await Promise.all([helper.preload(record),helper.preload(record)]);assert.equal(calls,2);
  helper.inspect([120000,null,null,null,null,null,0,120000]);assert.equal(chart.tooltip.textContent,'采样详情\n示例应用');assert.equal(calls,2);
  const fresh=new IntervalAppDetails(chart,async()=>{throw Error('persistent cache should avoid IPC');},()=>record,cache);
  await fresh.preload(record);chart.tooltip.textContent='重新进入';chart.marker=240000;fresh.inspect([240000]);assert.equal(chart.tooltip.textContent,'重新进入\n另一应用');
  await fresh.remove(3);assert.equal(disk.has(3),false);await fresh.preload(record);assert.equal(fresh.records.size,0);
  const{IntervalAppCache}=await import(url('interval-app-cache.js'));const persistent=new IntervalAppCache();let saved;
  persistent.run=async(mode,action)=>action({put:value=>{saved=value;return value;},get:()=>saved});
  await persistent.save(record,{names:new Map([[120000,'应用']]),loadedEnd:240000,cursor:240000,complete:true,retryCursor:null,retryAt:0});
  assert.ok(await persistent.read(record));
  assert.equal(await persistent.read({...record,app_revision:1}),null);
  assert.equal(await persistent.read({...record,end_elapsed:120000}),null);

  // Daily usage: deleted day reset, ranked stacks, and incomplete week/month averages.
  const{DailyUsageChart}=await import(url('daily-usage-chart.js'));
  const day=new Date(2026,10,15).getTime(),nodes={screenTimeTotal:{textContent:'1时'},screenTimeHint:{}};
  let cleared=false,tipHidden=false;
  const emptyChart=Object.assign(Object.create(DailyUsageChart.prototype),{
    day,pkg:null,dayToken:0,selected:8,data:{totalMs:3600000},entry:{dayStart:day,through:day+3600000},host:{},inspectionEnabled:false,
    node:id=>nodes[id],navigation(){},cancelPress(){},hideTip(){tipHidden=true;},drawEmpty(){cleared=true;},
    getCache:()=>({getHours:async()=>({dayStart:day,through:day}),getAllHourApps:async()=>[]})
  });
  await emptyChart.display(day);
  assert.equal(nodes.screenTimeTotal.textContent,'—');assert.equal(emptyChart.data,null);assert.ok(cleared&&tipHidden);

  const apps=[{pkg:'__other__',ms:180000},{pkg:'a',ms:90000},{pkg:'b',ms:60000},{pkg:'c',ms:60000},{pkg:'d',ms:30000}];
  const hourApps=[{apps:[{pkg:'b',ms:60000},{pkg:'d',ms:30000}]},{apps:apps.filter(row=>row.pkg!=='b'&&row.pkg!=='d')}];
  const hours=Array.from({length:24},(_,hour)=>({onMs:[90000,330000][hour]??0,coveredMs:hour<2?3600000:0}));
  const rankedChart=Object.assign(Object.create(DailyUsageChart.prototype),{
    colorApps:true,day,pkg:null,dayToken:0,host:{},inspectionEnabled:false,
    node:id=>nodes[id],formatDuration:String,navigation(){},drawEmpty(){},draw(data){this.data=data;},
    getCache:()=>({dayOverview:async()=>({entry:{dayStart:day,through:day+7200000,hours},apps,hourApps})})
  });
  const{ranks}=await rankedChart.display(day);
  assert.deepEqual([...ranks.keys()],['a','b','c']);
  assert.deepEqual(rankedChart.data.stacks[0],[{rank:ranks.get('b'),ms:60000},{rank:0,ms:30000}]);
  assert.equal(rankedChart.data.stacks[1].reduce((sum,segment)=>sum+segment.ms,0),hours[1].onMs);
  assert.deepEqual(rankedChart.data.stacks[2],[]);

  const{UsageWeekPanel}=await import(url('usage-week.js'));
  const{calendarMonth,firstUsageMonth,isoWeek,firstUsageWeek}=await import(url('usage-calendar.js'));
  const d0=new Date(2026,0,5).getTime(),d1=new Date(2026,0,6).getTime(),d2=new Date(2026,0,7).getTime();
  const summaries=[{dayStart:d0,through:d1,onMs:7200000,coveredMs:d1-d0},{dayStart:d1,through:d2,onMs:600000,coveredMs:600000}];
  const weekResult={summaries,apps:[{pkg:'app.a',ms:4200000},{pkg:'app.b',ms:1800000}],dayApps:new Map([[d0,[{pkg:'app.a',ms:3600000},{pkg:'app.b',ms:1800000}]],[d1,[{pkg:'app.a',ms:600000}]]]),appTotals:[{dayStart:d0,ms:3600000},{dayStart:d1,ms:600000}]};
  for(const [monthMode,appMode] of [[false,false],[true,false],[false,true]]){
    const wNodes=new Map(),wPanel=Object.assign(Object.create(UsageWeekPanel.prototype),{
      monthMode,appMode,token:0,period:monthMode?calendarMonth:isoWeek,firstPeriod:monthMode?firstUsageMonth:firstUsageWeek,
      node:id=>{if(!wNodes.has(id))wNodes.set(id,{setAttribute(){}});return wNodes.get(id);},draw(){},select(){},
      getCache:()=>({summaries:async()=>summaries,weeklyOverview:async()=>weekResult,weeklyApp:async()=>weekResult})
    });
    const displayed=await wPanel.display(d0,'example.app');
    assert.equal(wPanel.rows.find(row=>row.day===d1).known,true);
    assert.equal(wPanel.rows.find(row=>row.day===d1).complete,false);
    assert.equal(wNodes.get('usageWeekAverage').textContent,appMode?'1时':'2时');
    assert.equal(wNodes.get('usageWeekTotal').textContent,appMode?'总计 1时10分':'总计 2时10分');
    if(monthMode||appMode)assert.equal(wPanel.rows[0].stack,null);
    else assert.deepEqual(wPanel.rows[0].stack,[{rank:displayed.ranks.get('app.a'),ms:3600000},{rank:displayed.ranks.get('app.b'),ms:1800000},{rank:0,ms:1800000}]);
  }

  const{dayHeadingText,relativeDayLabel}=await import(url('daily-usage-chart.js'));
  const{relativeWeekLabel,relativeMonthLabel}=await import(url('usage-week.js'));
  const now=new Date(2026,11,11,14,0,0).getTime();
  assert.equal(dayHeadingText(new Date(2026,11,11).getTime()),'12月11日 周五');
  assert.equal(relativeDayLabel(new Date(2026,11,11).getTime(),now),'今天');
  assert.equal(relativeDayLabel(new Date(2026,11,10).getTime(),now),'昨天');
  assert.equal(relativeDayLabel(new Date(2026,11,9).getTime(),now),'前天');
  assert.equal(relativeDayLabel(new Date(2026,11,8).getTime(),now),'');
  assert.equal(relativeWeekLabel(isoWeek(now).start,now),'本周');
  assert.equal(relativeWeekLabel(isoWeek(new Date(2026,11,4).getTime()).start,now),'上周');
  assert.equal(relativeWeekLabel(isoWeek(new Date(2026,10,20).getTime()).start,now),'');
  assert.equal(relativeMonthLabel(calendarMonth(now).start,now),'本月');
  assert.equal(relativeMonthLabel(calendarMonth(new Date(2026,10,1).getTime()).start,now),'上月');
  assert.equal(relativeMonthLabel(calendarMonth(new Date(2026,9,1).getTime()).start,now),'');

  const swiped=[];
  const fakeStyle={transform:'',opacity:''};
  const swipeWeek=Object.assign(Object.create(UsageWeekPanel.prototype),{
    press:{id:1,x:200,y:50,index:2,horizontal:false},hold:null,
    plot:{style:fakeStyle},node:()=>null,canSwipe:()=>true,
    change(dir){swiped.push(dir);},select(){swiped.push('select');}
  });
  assert.equal(swipeWeek.move(193,56),true);
  assert.ok(fakeStyle.transform.includes('translateX(-'));
  assert.equal(swipeWeek.move(110,54),true);
  swipeWeek.end();
  assert.equal(fakeStyle.transform,'');
  assert.deepEqual(swiped,[1]);

  const{ScreenTimePanel}=await import(url('screen-time.js'));
  const daySwipes=[];
  const appStyle={transform:'',opacity:''};
  const appPanel=Object.assign(Object.create(ScreenTimePanel.prototype),{
    inspectionEnabled:false,onSwipe:dir=>daySwipes.push(dir),tipHost:null,hideTip(){},plot:{style:appStyle}
  });
  appPanel.startPress(1,100,40,5);
  assert.ok(appPanel.press);
  assert.equal(appPanel.movePress(190,42),true);
  assert.ok(appStyle.transform.includes('translateX(90px)'));
  appPanel.cancelPress();
  assert.equal(appStyle.transform,'');
  assert.deepEqual(daySwipes,[-1]);

  const prevIDB=globalThis.IDBKeyRange;globalThis.IDBKeyRange={bound:(a,b)=>[a,b]};
  const{DailyUsageCache}=await import(url('daily-usage-cache.js'));
  const mStart=new Date(2026,11,1).getTime(),mEnd=new Date(2027,0,1).getTime();
  const mDays=[new Date(2026,11,1).getTime(),new Date(2026,11,2).getTime(),new Date(2026,11,3).getTime()];
  const mSummaries=[
    {dayStart:mDays[0],through:mDays[1],onMs:7200000,coveredMs:86400000},
    {dayStart:mDays[1],through:mDays[2],onMs:5400000,coveredMs:86400000},
    {dayStart:mDays[2],through:mDays[2],onMs:0,coveredMs:0,deleted:true}
  ];
  const mDayApps=[
    {dayStart:mDays[0],apps:[{pkg:'app.big',label:'Big',ms:3000000},{pkg:'app.edge',label:'Edge',ms:120000},{pkg:'app.small',label:'Small',ms:120000}]},
    {dayStart:mDays[1],apps:[{pkg:'app.big',label:'Big',ms:2400000},{pkg:'app.edge',label:'Edge',ms:120000},{pkg:'app.small',label:'Small',ms:100000}]}
  ];
  let cachedMonth=null,dayAppReads=0;
  const fakeMonthCache=Object.assign(Object.create(DailyUsageCache.prototype),{
    zone:'UTC',prepareDays:async()=>{},
    transaction:async(names,mode,work)=>{
      let out;const s={
        summaries:{getAll:()=>{const r={};queueMicrotask(()=>r.onsuccess?.());return Object.defineProperty(r,'result',{get:()=>mSummaries});}},
        month_apps:{
          get:()=>{const r={};queueMicrotask(()=>r.onsuccess?.());return Object.defineProperty(r,'result',{get:()=>cachedMonth});},
          put:v=>{cachedMonth=v;}
        },
        day_apps:{getAll:()=>{dayAppReads++;const r={};queueMicrotask(()=>r.onsuccess?.());return Object.defineProperty(r,'result',{get:()=>mDayApps});}}
      };
      work(s,v=>{out=v;},()=>{},(st,k,fn)=>{const req=st.get(k);req.onsuccess=()=>fn(req.result);});
      await new Promise(r=>setTimeout(r,0));
      return out;
    }
  });
  const firstMonth=await fakeMonthCache.monthlyOverview(mStart,mEnd);
  assert.equal(firstMonth.effectiveDays,2);
  assert.equal(dayAppReads,1);
  assert.equal(firstMonth.apps.length,2);
  assert.equal(firstMonth.apps[0].pkg,'app.big');
  assert.equal(firstMonth.apps[0].ms,2700000);
  assert.equal(firstMonth.apps[1].pkg,'app.edge');
  assert.equal(firstMonth.apps[1].ms,120000);
  const secondMonth=await fakeMonthCache.monthlyOverview(mStart,mEnd);
  assert.equal(dayAppReads,1);
  assert.deepEqual(secondMonth.apps,firstMonth.apps);
  globalThis.IDBKeyRange=prevIDB;
}

async function csvExport(){
  const{csvCell,csvRow,saveCsv,recordCsv,performanceCsv}=await import(url('chart-export.js'));
  const{remainingEstimate,gameEnergyDisabled}=await import(url('estimate.js'));
  const{unscaledCurrent}=await import(url('record-display.js'));
  assert.equal(csvRow(['a,b','a"b',null,NaN,-2,'=formula']),'"a,b","a""b",,,-2,\'=formula\r\n');
  assert.equal(csvCell('line\nbreak'),'"line\nbreak"');

  const raw=[0,5000,80,-100,4000,1,0,2000,4000,4000,30,null,0,1700000000000,3,8];
  let page=0;const records=[];
  for await(const row of recordCsv(async(action,id,cursor,end)=>{
    assert.equal(action,'export_points');assert.equal(id,7);
    if(page++===0)return{record:{kind:'discharge',cell_count:2,start_wall:1700000000000},highDesignCapacity:true,end:2000,points:[raw],nextAfter:0};
    assert.equal(cursor,1);assert.equal(end,2001);
    const unclassified=[2000,...raw.slice(1)];unclassified[4]=8200;unclassified[6]=32;
    return{record:{kind:'discharge',cell_count:2,start_wall:1700000000000},end:2000,points:[unclassified],nextAfter:null};
  },7))records.push(row);
  assert.equal(records.length,3);assert.equal(records[1][4],-200);assert.equal(records[1][5],4);
  assert.equal(records[1][10],Number(remainingEstimate({rm:raw[1],voltage:raw[4],cellCount:2},null,true).whText));
  assert.equal(records[2][4],-100);assert.equal(records[2][5],8.2);assert.equal(records[2][10],null);

  const masked=[...raw];masked[6]=gameEnergyDisabled|unscaledCurrent;
  const game=[];for await(const row of recordCsv(async()=>({record:{kind:'discharge',fast_seconds:2,cell_count:2,start_wall:1700000000000},end:2000,points:[masked],nextAfter:null}),7))game.push(row);
  assert.equal(game[1][4],-100);assert.equal(game[1][10],null);assert.equal(game[1].at(-1),0);

  const perf=[];for await(const row of performanceCsv(async()=>({end:2,points:[[0,60,300,20,0,0,0,0,1200,50,42,4],[1,59.96],[2,null],[3,90]],wallTimes:[[0,1700000000000]],cursor:4,more:true,meta:{clusters:[{label:'CPU0-3'}],temperatureIndex:10,memoryIndex:11}}),9))perf.push(row);
  assert.equal(perf.length,4);assert.ok(perf[0].includes('CPU0-3频率_MHz'));assert.equal(perf[1].at(-1),4);
  assert.deepEqual(perf.slice(1).map(row=>row[2]),['60.0','60.0',null]);

  const extended=[];for await(const row of performanceCsv(async()=>({end:2,points:[[0,60],[1,59.8,...Array(8).fill(null),39.95],[2,60,...Array(8).fill(null),null]],cursor:2,more:false,meta:{minimumFpsIndex:10}}),9))extended.push(row);
  const minCol=extended[0].indexOf('最低帧率_FPS');assert.ok(minCol>=0&&!perf[0].includes(extended[0][minCol]));
  assert.deepEqual(extended.slice(1).map(row=>csvCell(row[minCol])),['','40.0','']);

  let output='',finished=0,cancelled=0;
  globalThis.window={AcoNative:{beginChartExport:()=>'test',appendChartExport:(id,text)=>{assert.equal(id,'test');output+=text;return true;},finishChartExport:()=>{finished++;return true;},cancelChartExport:()=>cancelled++}};
  async function* rows(){yield['标题'];for(let i=0;i<410;i++)yield[i,null];}
  await saveCsv('测试.csv',rows());assert.ok(output.startsWith('\ufeff标题\r\n')&&output.endsWith('409,\r\n'));assert.equal(finished,1);assert.equal(cancelled,0);
  window.AcoNative.appendChartExport=()=>false;await assert.rejects(saveCsv('测试.csv',rows()),/暂存失败/);assert.equal(cancelled,1);
  async function* failing(){yield['ok'];throw Error('分页失败');}
  await assert.rejects(saveCsv('测试.csv',failing()),/分页失败/);assert.equal(cancelled,2);
}

runCases([scales,chartTimes,hitGeometry,interpolationAndTemperature,screenOffProjection,performanceChartAndLifecycle,intervalAppsAndDailyUsage,csvExport])
  .then(()=>console.log('Charts & export: scales, times, hit geometry, screen-off, performance, daily/period usage and CSV export passed'))
  .catch(error=>{console.error(error);process.exitCode=1;});
