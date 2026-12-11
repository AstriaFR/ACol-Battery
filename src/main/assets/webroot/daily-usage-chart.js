import{ScreenTimePanel}from'./screen-time.js';
import{midnight,nextDate,dailyView,neighboringDates,canDeleteUsageDay}from'./daily-usage-cache.js';
import{appRowsFromTotals}from'./screen-time-cache.js';
import{drawUsageStack,rankUsageApps,svg,usageSegments}from'./usage-stack.js';
import{readUsagePage}from'./usage-navigation.js';
export const clock=hour=>`${String(hour).padStart(2,'0')}:00`;
export const dateText=wall=>{const d=new Date(wall);return`${d.getFullYear()}/${String(d.getMonth()+1).padStart(2,'0')}/${String(d.getDate()).padStart(2,'0')}`};
const weekDays=['周日','周一','周二','周三','周四','周五','周六'];
export const dayHeadingText=wall=>{const d=new Date(wall);return`${d.getMonth()+1}月${d.getDate()}日 ${weekDays[d.getDay()]}`};
export function relativeDayLabel(day,now=Date.now()){
  const today=midnight(now);
  if(day===today)return'今天';
  if(day===nextDate(today,-1))return'昨天';
  if(day===nextDate(today,-2))return'前天';
  return'';
}
export function roundedDuration(ms){
  if(ms>0&&ms<30000)return'不足1分';
  const minutes=Math.round(Math.max(0,ms)/60000),hours=Math.floor(minutes/60),rest=minutes%60;
  return hours?`${hours}时${rest?`${rest}分`:''}`:`${minutes}分`;
}
export class DailyUsageChart extends ScreenTimePanel{
  constructor(api,options){
    super(api,{prefix:options.prefix,hint:options.hint??'每日亮屏时长 · 长按小时查看应用',inspect:options.inspect,tipHost:options.tipHost,minuteUnit:'分',onSwipe:options.onSwipe});
    this.formatDate=options.formatDate??dateText;this.formatDuration=options.formatDuration??roundedDuration;
    this.colorApps=options.prefix==='usageDay';
    if(this.colorApps){
      this.deleteButton=document.createElement('button');this.deleteButton.type='button';this.deleteButton.className='usage-day-delete';this.deleteButton.textContent='删除当天数据';this.deleteButton.hidden=true;
      const hint=this.node('screenTimeHint'),footer=document.createElement('div');footer.className='usage-day-footer';hint.before(footer);footer.append(hint,this.deleteButton);
      this.deleteButton.onclick=()=>this.onDeleteDay?.(this.day);
    }
    this.getCache=options.getCache;this.cache=this.getCache();this.onDate=options.onDate;this.day=midnight(Date.now());this.dayToken=0;this.navToken=0;this.pkg=null;this.peekCache=new Map();
  }
  close(){this.dayToken++;this.navToken++;this.cancelPress(true);this.clearPeek();this.clearOutgoing();this.pendingTransition=null;this.hideTip();}
  async navigation(){
    const day=this.day,token=++this.navToken;this.node('screenTimeDate').textContent=this.formatDate(day);this.node('screenTimeDate').setAttribute('aria-label',dateText(day));
    const heading=this.node('screenTimeHeading'),badge=this.node('screenTimeBadge'),rel=relativeDayLabel(day);
    if(heading)heading.textContent=dayHeadingText(day);
    if(badge){badge.textContent=rel;badge.hidden=!rel;}
    this.node('screenTimePrev').disabled=true;this.node('screenTimeNext').disabled=true;
    try{
      const neighbors=neighboringDates(day,await this.getCache().neighbors(day));if(token!==this.navToken)return;
      this.previousDay=neighbors.previous;this.nextDay=neighbors.next;
      this.node('screenTimePrev').disabled=neighbors.previous===null;this.node('screenTimeNext').disabled=neighbors.next===null;
      this.prefetchNeighbors(neighbors.previous,neighbors.next);
    }catch{if(token===this.navToken)this.previousDay=this.nextDay=null;}
  }
  canSwipe(direction){return direction<0?Number.isFinite(this.previousDay):Number.isFinite(this.nextDay);}
  prefetchNeighbors(prev,next){
    const cache=this.getCache();if(!cache)return;
    for(const target of [prev,next]){
      if(!Number.isFinite(target))continue;
      const key=`${target}:${this.pkg||''}`;
      this.peekCache??=new Map();if(this.peekCache.has(key))continue;
      Promise.resolve().then(async()=>{
        try{
          if(this.colorApps&&cache.dayOverview){const ov=await cache.dayOverview(target);if(ov?.entry){const d=dailyView(ov.entry);const r=rankUsageApps(ov.apps??[]);d.stacks=d.hours.map((ms,h)=>usageSegments(ms,ov.hourApps?.[h]?.apps??[],r));this.peekCache.set(key,d);}}
          else if(this.pkg&&cache.getHours&&cache.getAppHours){const[e,a]=await Promise.all([cache.getHours(target),cache.getAppHours(target,this.pkg)]);if(e){const d=dailyView(e);d.hours=a?.ms??Array(24).fill(0);d.totalMs=d.hours.reduce((n,v)=>n+v,0);this.peekCache.set(key,d);}}
          else if(cache.getHours){const e=await cache.getHours(target);if(e)this.peekCache.set(key,dailyView(e));}
          while(this.peekCache.size>12)this.peekCache.delete(this.peekCache.keys().next().value);
        }catch{}
      });
    }
  }
  buildPeekPlot(direction){
    const target=direction<0?this.previousDay:this.nextDay;if(!Number.isFinite(target)||!this.plot?.cloneNode)return null;
    const key=`${target}:${this.pkg||''}`,data=this.peekCache?.get(key)??{hours:Array(24).fill(0),covered:Array(24).fill(0),coveredMs:0,totalMs:0};
    const clone=this.plot.cloneNode(false);clone.removeAttribute('id');
    const hours=data.hours??[],covered=data.covered??[],{maximum,divisor}=this.chartScale(hours);
    for(let i=0;i<4;i++)clone.append(svg('line',{x1:0,x2:288,y1:7+i*42,y2:7+i*42,class:`screen-time-grid${i===3?' baseline':''}`}));
    for(const hour of [0,3,6,9,12,15,18,21,23])clone.append(svg('line',{x1:(hour+.5)*12,x2:(hour+.5)*12,y1:7,y2:133,class:'screen-time-grid vertical'}));
    for(let hour=0;hour<24;hour++){
      const value=Math.max(0,Number(hours[hour])||0),known=(covered[hour]??0)>0;
      if(known&&value>0){
        const height=Math.max(.5,value/divisor/maximum*126),bar={x:hour*12+2.5,y:133-height,width:7,height,rx:2};
        if(data.stacks)drawUsageStack(clone,bar,data.stacks[hour],value,`peek-${target}-${hour}`);
        else clone.append(svg('rect',{...bar,class:'screen-time-bar'}));
      }
    }
    return clone;
  }
  changeDay(amount){const day=amount<0?this.previousDay:this.nextDay;if(Number.isFinite(day)){const dir=amount<0?-1:1;if(!this.pendingTransition)this.commitSlide(dir,0);this.onDate(day);}}
  async display(day,pkg=null,label='',initial=null){
    const changed=day!==this.day||pkg!==this.pkg,token=++this.dayToken;this.day=day;this.pkg=pkg;this.label=label;this.cache=this.getCache();
    if(changed){this.hourDetails=null;this.selected=null;this.entry=null;this.data=null;this.cancelPress();this.hideTip();}
    this.host.hidden=false;if(this.deleteButton)this.deleteButton.hidden=!canDeleteUsageDay(day);this.navigation();
    if(!this.entry&&!this.pendingTransition){this.drawEmpty();this.node('screenTimeTotal').textContent='—';this.node('screenTimeHint').textContent='正在读取当天缓存…';}
    try{
      const overview=this.colorApps?await (initial??readUsagePage(this.cache,{page:'usage-day',day})):null;
      const [entry,app,hourApps]=overview?[overview.entry,null,overview.hourApps]:
        await (initial??(pkg?readUsagePage(this.cache,{page:'usage-app',day,pkg}):
          Promise.all([this.cache.getHours(day),null,this.cache.getAllHourApps(day)])));
      if(token!==this.dayToken)return;
      const ranks=overview?rankUsageApps(overview.apps):null;
      this.entry=entry;this.app=app;
      this.hourDetails=this.inspectionEnabled?Array.from({length:24},(_,hour)=>{
        const values=app?[{pkg,ms:app.ms[hour]??0,label:app.label||label||pkg}]:(hourApps[hour]?.apps??[]),labels=Object.fromEntries(values.map(row=>[row.pkg,row.label]));
        const a=new Date(day),b=new Date(day);a.setHours(hour,0,0,0);b.setHours(hour+1,0,0,0);const expected=Math.max(0,Math.min(b.getTime(),entry.through)-a.getTime());
        return{rows:appRowsFromTotals(new Map(values.map(row=>[row.pkg,row.ms])),labels),known:entry.hours[hour].coveredMs>0,partial:entry.hours[hour].coveredMs+1000<expected};
      }):null;
      if(entry.through===entry.dayStart){
        this.data=null;this.selected=null;this.cancelPress();this.hideTip();this.drawEmpty();
        if(this.pendingTransition){const t=this.pendingTransition;this.pendingTransition=null;this.animateSwipe(t.dir,t.fromOffset);}
        this.node('screenTimeTotal').textContent='—';this.node('screenTimeHint').textContent='尚无已缓存的使用数据';return{apps:[],ranks};
      }
      const data=dailyView(entry);
      if(app){data.hours=app.ms;data.totalMs=app.ms.reduce((n,ms)=>n+ms,0);}
      if(ranks){
        data.appRanks=ranks;
        data.stacks=data.hours.map((ms,hour)=>usageSegments(ms,hourApps[hour]?.apps??[],ranks));
      }
      this.draw(data);if(this.pendingTransition){const t=this.pendingTransition;this.pendingTransition=null;this.animateSwipe(t.dir,t.fromOffset);}if(data.coveredMs>0)this.node('screenTimeTotal').textContent=this.formatDuration(data.totalMs);
      if(overview)return{apps:overview.apps,ranks};
    }catch{this.pendingTransition=null;if(token===this.dayToken)this.node('screenTimeHint').textContent='当天缓存暂不可用';}
  }
  animateSwipe(dir,fromOffset=dir*288){
    if(globalThis.matchMedia?.('(prefers-reduced-motion: reduce)').matches)return;
    const ease='cubic-bezier(.22,1,.36,1)';
    if(this.plot?.animate){try{this.plot.animate([{transform:`translateX(${fromOffset}px)`},{transform:'translateX(0)'}],{duration:260,easing:ease});}catch{}}
    for(const id of ['screenTimeHeading','screenTimeBadge','screenTimeTotal','screenTimeDate']){
      const el=this.node(id);
      if(el?.animate&&!el.hidden){try{el.animate([{opacity:.35,transform:`translateX(${dir*14}px)`},{opacity:1,transform:'translateX(0)'}],{duration:220,easing:ease});}catch{}}
    }
  }
  select(hour){
    super.select(hour);if(!this.entry||this.entry.through===this.entry.dayStart)return;
    if(this.selected===null)this.node('screenTimeHint').textContent=this.data?.unknownMs>1000?'部分历史时段暂无数据':this.pkg?'左右滑动切页 · 当天应用时长':this.defaultHint;
    else this.setTimeHint(`${clock(this.selected)}—${clock(this.selected+1)}`,(this.data?.covered[this.selected]??0)>0?this.formatDuration(this.data.hours[this.selected]):'暂无分时数据');
  }
}
