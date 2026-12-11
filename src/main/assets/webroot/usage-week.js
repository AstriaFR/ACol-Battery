import{isoWeek,moveWeek,firstUsageWeek,calendarMonth,moveMonth,firstUsageMonth}from'./usage-calendar.js';
import{roundedDuration,dateText}from'./daily-usage-chart.js';
import{midnight,canDeleteUsageWeek}from'./daily-usage-cache.js';
import{drawUsageStack,rankUsageApps,svg,usageSegments}from'./usage-stack.js';
import{readUsagePage}from'./usage-navigation.js';
const names=['一','二','三','四','五','六','日'];
export function relativeWeekLabel(weekStart,now=Date.now()){
  const current=isoWeek(now).start;
  if(weekStart===current)return'本周';
  if(weekStart===moveWeek(current,-1).start)return'上周';
  return'';
}
export function relativeMonthLabel(monthStart,now=Date.now()){
  const current=calendarMonth(now).start;
  if(monthStart===current)return'本月';
  if(monthStart===moveMonth(current,-1).start)return'上月';
  return'';
}
export class UsageWeekPanel{
  constructor(getCache,navigate,options={}){
    this.node=id=>document.getElementById(id.replace(/^usageWeek/,options.prefix??'usageWeek'));this.appMode=!!options.app;this.monthMode=!!options.month;this.page=this.monthMode?'usage-month':this.appMode?'usage-app-week':'usage-week';this.period=this.monthMode?calendarMonth:isoWeek;this.firstPeriod=this.monthMode?firstUsageMonth:firstUsageWeek;this.periodText=this.monthMode?'本月':'本周';
    this.getCache=getCache;this.navigate=navigate;this.plot=this.node('usageWeekPlot');this.token=0;this.selected=null;this.peekCache=new Map();
    if(this.page==='usage-week'){
      this.deleteButton=this.node('usageWeekDelete');
      this.deleteButton.onclick=()=>this.onDeleteWeek?.(this.week);
    }
    this.node('usageWeekPrev').onclick=()=>this.change(-1);this.node('usageWeekNext').onclick=()=>this.change(1);
    this.plot.addEventListener('click',event=>{if(Date.now()<this.suppressClickUntil)return;const bar=event.target.closest('[data-day]');if(bar)this.select(Number(bar.dataset.day));});
    this.plot.addEventListener('keydown',event=>{const bar=event.target.closest('[data-day]');if(!bar)return;if(event.key===' '){event.preventDefault();this.select(Number(bar.dataset.day));}else if(event.key==='Enter'){event.preventDefault();this.openDay(Number(bar.dataset.day));}});
    this.plot.addEventListener('pointerdown',event=>{const bar=event.target.closest('[data-day]');if(!bar||event.isPrimary===false||event.button!==0)return;if(this.press?.id===null){this.press.id=event.pointerId;return;}this.begin(event.pointerId,event.clientX,event.clientY,Number(bar.dataset.day));});
    this.plot.addEventListener('pointermove',event=>{if(this.press?.id===event.pointerId&&this.move(event.clientX,event.clientY)&&event.cancelable)event.preventDefault();},{passive:false});
    this.plot.addEventListener('pointerup',event=>{if(this.press?.id===event.pointerId)this.end()});
    this.plot.addEventListener('pointercancel',()=>{if(this.press?.touchId===undefined)this.cancel()});
    this.plot.addEventListener('touchstart',event=>{if(event.touches.length!==1){this.cancel();return;}const touch=event.touches[0];if(!this.press){const bounds=this.plot.getBoundingClientRect(),index=Math.max(0,Math.min((this.week?.days.length??7)-1,Math.floor((touch.clientX-bounds.left)/bounds.width*(this.week?.days.length??7))));this.begin(null,touch.clientX,touch.clientY,index);}this.press.touchId=touch.identifier;},{passive:true});
    this.plot.addEventListener('touchmove',event=>{if(!this.press)return;const touch=Array.from(event.touches).find(item=>item.identifier===this.press.touchId);if(event.touches.length!==1)this.cancel();else if(touch&&this.move(touch.clientX,touch.clientY)&&event.cancelable)event.preventDefault();},{passive:false});
    this.plot.addEventListener('touchend',()=>this.end(),{passive:true});this.plot.addEventListener('touchcancel',()=>this.cancel(),{passive:true});
    document.addEventListener('visibilitychange',()=>{if(document.hidden)this.cancel()});
  }
  canSwipe(amount){
    if(!this.week)return false;
    const week=(this.monthMode?moveMonth:moveWeek)(this.week.start,amount);
    return week.start>=this.firstPeriod().start&&week.start<=this.period(Date.now()).start;
  }
  plotWidth(){return this.plot?.getBoundingClientRect?.().width||288;}
  clearPeek(){this.peekEl?.remove?.();this.peekEl=null;this.peekDir=0;}
  clearOutgoing(){this.outgoingEl?.remove?.();this.outgoingEl=null;}
  dragTargets(){return[this.plot,this.node('usageWeekAxis')].filter(el=>el&&el.style);}
  prefetchNeighbors(){
    const cache=this.getCache?.();if(!cache||!this.week)return;
    for(const amount of [-1,1]){
      if(!this.canSwipe(amount))continue;
      const w=(this.monthMode?moveMonth:moveWeek)(this.week.start,amount),key=`${this.page}:${w.start}:${this.pkg||''}`;
      this.peekCache??=new Map();if(this.peekCache.has(key))continue;
      Promise.resolve().then(async()=>{
        try{
          const res=await readUsagePage(cache,{page:this.page,day:w.start,pkg:this.pkg});
          if(res){this.peekCache.set(key,{week:w,result:res});while(this.peekCache.size>8)this.peekCache.delete(this.peekCache.keys().next().value);}
        }catch{}
      });
    }
  }
  buildPeekPlot(direction){
    if(!this.week||!this.plot?.cloneNode)return null;
    const w=(this.monthMode?moveMonth:moveWeek)(this.week.start,direction),key=`${this.page}:${w.start}:${this.pkg||''}`;
    const cached=this.peekCache?.get(key),clone=this.plot.cloneNode(false);clone.removeAttribute('id');
    const count=w.days.length,width=288/count,today=midnight(Date.now());
    let rows=null;
    if(cached?.result){
      const r=cached.result,byDay=new Map((r.summaries??[]).map(row=>[row.dayStart,row])),byApp=new Map((r.appTotals??[]).map(row=>[row.dayStart,row]));
      const ranks=this.monthMode||this.appMode?null:rankUsageApps(r.apps??[]);
      rows=w.days.map(date=>{
        const data=byDay.get(date),known=date<=today&&Number.isFinite(data?.onMs)&&data.onMs>=0&&data.coveredMs>0;
        const ms=this.appMode?(byApp.get(date)?.ms??0):(data?.onMs??0);
        const stack=known&&ranks?usageSegments(ms,r.dayApps?.get(date)??[],ranks):null;
        return{known,ms:known?ms:0,stack};
      });
    }
    const maximum=Math.max(3,Math.ceil(Math.max(0,...(rows??[]).map(row=>row.ms/3600000))/3)*3);
    for(let i=0;i<4;i++)clone.append(svg('line',{x1:0,x2:288,y1:7+i*42,y2:7+i*42,class:'screen-time-grid'}));
    for(let i=0;i<count;i++){
      const row=rows?.[i],x=width*(i+.5);clone.append(svg('line',{x1:x,x2:x,y1:7,y2:133,class:'screen-time-grid vertical'}));
      if(row?.known){
        const height=Math.max(1,row.ms/3600000/maximum*126),bar={x:i*width+width*(this.monthMode?.19:.22),y:133-height,width:width*(this.monthMode?.62:.56),height,rx:this.monthMode?1.2:3};
        if(row.stack)drawUsageStack(clone,bar,row.stack,row.ms,`peek-${w.start}-${i}`);
        else clone.append(svg('rect',{...bar,class:'screen-time-bar'}));
      }
    }
    return clone;
  }
  ensurePeek(direction){
    if(this.peekDir===direction&&this.peekEl)return this.peekEl;
    this.clearPeek();
    const host=this.plot?.parentElement;if(!host)return null;
    const svgEl=this.buildPeekPlot(direction);if(!svgEl)return null;
    svgEl.classList.add('screen-time-carousel-ghost');
    host.append(svgEl);this.peekEl=svgEl;this.peekDir=direction;
    return svgEl;
  }
  fadeSummary(progress){
    for(const id of ['usageWeekRange','usageWeekBadge','usageWeekAverage','usageWeekTotal','usageWeekDate']){
      const el=this.node?.(id);if(el?.style&&!el.hidden)el.style.opacity=progress>0?String(Math.max(.35,1-progress*.65)):'';
    }
  }
  setDragOffset(offset,direction=0,allowed=true){
    const width=this.plotWidth();
    for(const el of this.dragTargets())el.style.transform=offset?`translateX(${offset}px)`:'';
    if(allowed&&direction){
      const peek=this.ensurePeek(direction);
      if(peek?.style)peek.style.transform=`translateX(${offset+direction*width}px)`;
      this.fadeSummary(Math.min(1,Math.abs(offset)/(width*.45)));
    }else{
      this.clearPeek();this.fadeSummary(0);
    }
  }
  snapBackDrag(){
    const width=this.plotWidth(),reduced=globalThis.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
    const ease='cubic-bezier(.22,1,.36,1)';
    for(const el of this.dragTargets()){
      const fromT=el.style.transform;el.style.transform='';
      if(!reduced&&fromT&&el.animate){try{el.animate([{transform:fromT},{transform:'translateX(0)'}],{duration:220,easing:ease});}catch{}}
    }
    if(this.peekEl){
      const peek=this.peekEl,dir=this.peekDir,fromT=peek.style.transform;this.peekEl=null;this.peekDir=0;
      if(!reduced&&fromT&&peek.animate){
        try{
          const anim=peek.animate([{transform:fromT},{transform:`translateX(${dir*width}px)`}],{duration:220,easing:ease});
          anim.finished.then(()=>peek.remove(),()=>peek.remove());
        }catch{peek.remove();}
      }else peek.remove();
    }
    for(const id of ['usageWeekRange','usageWeekBadge','usageWeekAverage','usageWeekTotal','usageWeekDate']){
      const el=this.node?.(id);
      if(el?.style){const fromO=el.style.opacity;el.style.opacity='';if(!reduced&&fromO&&el.animate){try{el.animate([{opacity:Number(fromO)},{opacity:1}],{duration:200,easing:ease});}catch{}}}
    }
  }
  commitSlide(direction,fromOffset=0){
    const width=this.plotWidth(),reduced=globalThis.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
    const ease='cubic-bezier(.22,1,.36,1)';
    this.clearPeek();this.clearOutgoing();
    for(const el of this.dragTargets())el.style.transform='';
    for(const id of ['usageWeekRange','usageWeekBadge','usageWeekAverage','usageWeekTotal','usageWeekDate']){const el=this.node?.(id);if(el?.style)el.style.opacity='';}
    this.pendingTransition={dir:direction,fromOffset:fromOffset+direction*width};
    const host=this.plot?.parentElement;
    if(!reduced&&host&&this.plot?.cloneNode){
      const ghost=this.plot.cloneNode(true);
      ghost.removeAttribute('id');ghost.classList.add('screen-time-carousel-ghost');
      host.append(ghost);this.outgoingEl=ghost;
      if(ghost.animate){
        try{
          const anim=ghost.animate([{transform:`translateX(${fromOffset}px)`},{transform:`translateX(${-direction*width}px)`}],{duration:260,easing:ease});
          const done=()=>{if(this.outgoingEl===ghost)this.outgoingEl=null;ghost.remove();};
          anim.finished.then(done,done);
        }catch{ghost.remove();this.outgoingEl=null;}
      }else{ghost.remove();this.outgoingEl=null;}
    }
  }
  begin(id,x,y,index){
    this.cancel();const press={id,x,y,index,horizontal:false};this.press=press;
    this.hold=setTimeout(()=>{if(this.press!==press)return;this.suppressClickUntil=Date.now()+800;this.cancel();this.openDay(index);},350);
  }
  move(x,y){
    const press=this.press;if(!press)return false;
    const now=Date.now(),dt=now-(press.lastTime??now);
    if(press.lastX===undefined){press.lastX=x;press.lastTime=now;press.vx=0;}
    else if(x!==press.lastX||dt>=40){press.vx=(x-press.lastX)/Math.max(1,dt);press.lastX=x;press.lastTime=now;}
    press.currentX=x;press.currentY=y;
    const rawDx=x-press.x,dx=Math.abs(rawDx),dy=Math.abs(y-press.y);
    if(!press.horizontal&&dy>18&&dy>dx*1.35){this.suppressClickUntil=Date.now()+400;this.cancel();return false;}
    if(press.horizontal||dx>=6&&dx>=dy){
      clearTimeout(this.hold);this.hold=null;press.horizontal=true;
      const direction=rawDx<0?1:-1,allowed=this.canSwipe(direction),width=this.plotWidth();
      const offset=allowed?Math.max(-width*.92,Math.min(width*.92,rawDx)):Math.max(-28,Math.min(28,rawDx*.22));
      press.dragOffset=offset;press.dragDir=direction;press.dragAllowed=allowed;
      this.setDragOffset(offset,direction,allowed);
      return true;
    }
    return press.horizontal;
  }
  end(){const press=this.press;if(!press)return;this.cancel();this.suppressClickUntil=Date.now()+400;if(!press.horizontal)this.select(press.index);}
  cancel(skipSnap=false){
    clearTimeout(this.hold);this.hold=null;const press=this.press;this.press=null;
    if(press?.horizontal&&!skipSnap){
      const width=this.plotWidth(),dx=Math.abs(press.dragOffset??0),vx=Date.now()-(press.lastTime??0)<=100?Math.abs(press.vx??0):0;
      const flick=vx>=0.22&&Math.abs((press.currentX??press.x)-press.x)>=20;
      if(press.dragAllowed&&(dx>=width*.16||flick)){
        this.suppressClickUntil=Date.now()+800;
        this.commitSlide(press.dragDir,press.dragOffset??0);
        this.change(press.dragDir);
        return;
      }
      this.snapBackDrag();
    }else if(!skipSnap){this.setDragOffset(0,0,false);}
  }
  close(){this.token++;this.cancel(true);this.clearPeek();this.clearOutgoing();this.pendingTransition=null;}
  change(amount){if(!this.canSwipe(amount))return;const week=(this.monthMode?moveMonth:moveWeek)(this.week.start,amount),dir=amount<0?-1:1;if(!this.pendingTransition)this.commitSlide(dir,0);this.navigate({page:this.page,day:week.start,...(this.appMode?{pkg:this.pkg,label:this.label}:{})},false);}
  async display(day,pkg=null,label='',initial=null){
    const token=++this.token;let week=this.period(day);if(week.year<2026)week=this.firstPeriod();
    const changed=this.week?.start!==week.start||this.appMode&&this.pkg!==pkg;this.week=week;this.pkg=this.appMode?pkg:null;this.label=label||pkg;if(changed)this.cancel();
    if(changed)this.selected=week.days.indexOf(midnight(day));
    this.node('usageWeekRange').textContent=`${dateText(week.start)}—${dateText(week.days.at(-1))}`;
    const badge=this.node('usageWeekBadge'),rel=this.monthMode?relativeMonthLabel(week.start):relativeWeekLabel(week.start);
    if(badge){badge.textContent=rel;badge.hidden=!rel;}
    this.node('usageWeekDate').textContent=week.label;this.node('usageWeekDate').setAttribute('aria-label',this.monthMode?`${week.year}年${week.number}月`:`${week.year}年第${week.number}周`);
    this.node('usageWeekPrev').disabled=week.start<=this.firstPeriod().start;this.node('usageWeekNext').disabled=week.start>=this.period(Date.now()).start;
    if(changed&&!this.pendingTransition){if(this.deleteButton)this.deleteButton.hidden=true;this.rows=null;this.data=null;this.node('usageWeekAverage').textContent='—';this.node('usageWeekAverageLabel').textContent='日均';this.node('usageWeekTotal').textContent='总计 —';this.node('usageWeekHint').textContent=`正在读取${this.periodText}汇总…`;this.draw();}
    try{
      // Monthly charts read only daily summaries; weekly app views use their bounded totals.
      const result=await (initial??readUsagePage(this.getCache(),{page:this.page,day:week.start,pkg:this.pkg}));
      if(token!==this.token)return;
      this.data=result;const byDay=new Map(result.summaries.map(row=>[row.dayStart,row])),byApp=new Map((result.appTotals??[]).map(row=>[row.dayStart,row])),today=midnight(Date.now());
      const ranks=this.monthMode||this.appMode?null:rankUsageApps(result.apps??[]);
      if(this.deleteButton)this.deleteButton.hidden=!canDeleteUsageWeek(week)||!result.summaries.some(row=>!row.deleted&&row.through>row.dayStart);
      this.rows=week.days.map((date,index)=>{
        const data=byDay.get(date),end=week.days[index+1]??week.end;
        const known=date<=today&&Number.isFinite(data?.onMs)&&data.onMs>=0&&data.coveredMs>0;
        const complete=known&&end<=today&&data.through>=end&&data.coveredMs>=end-date;
        const ms=this.appMode?(byApp.get(date)?.ms??0):(data?.onMs??0);
        const stack=known&&ranks?usageSegments(ms,result.dayApps?.get(date)??[],ranks):null;
        return{day:date,known,complete,ms:known?ms:0,future:date>today,stack};
      });
      const known=this.rows.filter(row=>row.known),total=known.reduce((n,row)=>n+row.ms,0),completed=known.filter(row=>row.complete);
      this.node('usageWeekAverageLabel').textContent=completed.length?`${completed.length}日均`:'日均';
      this.node('usageWeekAverage').textContent=completed.length?roundedDuration(completed.reduce((n,row)=>n+row.ms,0)/completed.length):'—';
      this.node('usageWeekTotal').textContent=known.length?`总计 ${roundedDuration(total)}`:'总计 —';
      this.draw();if(this.pendingTransition){const t=this.pendingTransition;this.pendingTransition=null;this.animateSwipe(t.dir,t.fromOffset);}this.prefetchNeighbors();this.select(this.selected);return {...result,ranks};
    }catch{this.pendingTransition=null;if(token===this.token)this.node('usageWeekHint').textContent=`${this.periodText}汇总暂不可用`;}
  }
  refresh(day){if(this.week&&day>=this.week.start&&day<this.week.end&&!this.node('usageWeekDetail').hidden)return this.display(this.week.start,this.pkg,this.label);}
  animateSwipe(dir,fromOffset=dir*288){
    if(globalThis.matchMedia?.('(prefers-reduced-motion: reduce)').matches)return;
    const ease='cubic-bezier(.22,1,.36,1)';
    for(const el of this.dragTargets())if(el.animate){try{el.animate([{transform:`translateX(${fromOffset}px)`},{transform:'translateX(0)'}],{duration:260,easing:ease});}catch{}}
    for(const id of ['usageWeekRange','usageWeekBadge','usageWeekAverage','usageWeekTotal','usageWeekDate']){
      const el=this.node(id);
      if(el?.animate&&!el.hidden){try{el.animate([{opacity:.35,transform:`translateX(${dir*14}px)`},{opacity:1,transform:'translateX(0)'}],{duration:220,easing:ease});}catch{}}
    }
  }
  draw(){
    this.plot.replaceChildren();const maximum=Math.max(3,Math.ceil(Math.max(0,...(this.rows??[]).map(row=>row.ms/3600000))/3)*3),count=this.week.days.length,width=288/count;
    for(let i=0;i<4;i++){const y=7+i*42;this.plot.append(svg('line',{x1:0,x2:288,y1:y,y2:y,class:'screen-time-grid'}));this.node('usageWeekY').children[i].textContent=String(maximum*(3-i)/3);}
    const axis=this.node('usageWeekAxis');axis.replaceChildren();
    for(let i=0;i<count;i++){
      const date=this.week.days[i],row=this.rows?.[i],known=!!row?.known,x=width*(i+.5),group=svg('g',{'data-day':i,class:`usage-week-day${i===this.selected?' selected':''}`,role:'button',tabindex:0,'aria-label':`${dateText(date)}${this.monthMode?'':`，周${names[i]}`}，${known?roundedDuration(row.ms):'暂无数据'}`});
      this.plot.append(svg('line',{x1:x,x2:x,y1:7,y2:133,class:'screen-time-grid vertical'}));group.append(svg('rect',{x:i*width,y:0,width,height:140,fill:'transparent'}));
      if(known){
        const height=Math.max(1,row.ms/3600000/maximum*126);
        const bar={x:i*width+width*(this.monthMode ? .19 : .22),y:133-height,width:width*(this.monthMode ? .62 : .56),height,rx:this.monthMode?1.2:3};
        if(row.stack)drawUsageStack(group,bar,row.stack,row.ms,`${this.plot.id}-${i}`);
        else group.append(svg('rect',{...bar,class:'screen-time-bar'}));
      }
      this.plot.append(group);
      if(!this.monthMode||i===0||(i+1)%5===0&&i<count-3||i===count-1){const label=document.createElement('span');label.style.left=`${(i+.5)/count*100}%`;if(!this.monthMode){const weekday=document.createElement('b');weekday.textContent=`周${names[i]}`;label.append(weekday);}const number=document.createElement('small');number.textContent=String(new Date(date).getDate()).padStart(2,'0');label.append(number);axis.append(label);}
    }
    this.node('usageWeekEmpty').hidden=!!this.rows?.some(row=>row.known);
  }
  select(index){
    this.selected=Number.isInteger(index)&&index>=0&&index<(this.week?.days.length??0)?index:null;
    for(const node of this.plot.querySelectorAll('[data-day]'))node.classList.toggle('selected',Number(node.dataset.day)===this.selected);
    if(this.selected===null){this.node('usageWeekHint').textContent='左右滑动切页 · 短按查看，长按打开';return;}
    const row=this.rows?.[this.selected],date=this.week.days[this.selected];
    const duration=document.createElement('span');duration.className='usage-hint-duration';duration.textContent=row?.known?roundedDuration(row.ms):row?.future?'尚未到这一天':'暂无已缓存数据';
    this.node('usageWeekHint').replaceChildren(`${dateText(date)} · `,duration);
  }
  openDay(index){if(!this.week||index<0||index>=this.week.days.length)return;const day=this.week.days[index];this.select(index);if(day<=midnight(Date.now()))this.navigate({page:this.appMode?'usage-app':'usage-day',day,...(this.appMode?{pkg:this.pkg,label:this.label}:{})},true);}
}
