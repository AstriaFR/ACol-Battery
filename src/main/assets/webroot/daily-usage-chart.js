import{ScreenTimePanel}from'./screen-time.js';
import{midnight,dailyView,neighboringDates,canDeleteUsageDay}from'./daily-usage-cache.js';
import{appRowsFromTotals}from'./screen-time-cache.js';
import{rankUsageApps,usageSegments}from'./usage-stack.js';
import{readUsagePage}from'./usage-navigation.js';
export const clock=hour=>`${String(hour).padStart(2,'0')}:00`;
export const dateText=wall=>{const d=new Date(wall);return`${d.getFullYear()}/${String(d.getMonth()+1).padStart(2,'0')}/${String(d.getDate()).padStart(2,'0')}`};
export function roundedDuration(ms){
  if(ms>0&&ms<30000)return'不足1分';
  const minutes=Math.round(Math.max(0,ms)/60000),hours=Math.floor(minutes/60),rest=minutes%60;
  return hours?`${hours}时${rest?`${rest}分`:''}`:`${minutes}分`;
}
export class DailyUsageChart extends ScreenTimePanel{
  constructor(api,options){
    super(api,{prefix:options.prefix,hint:'每日亮屏时长 · 长按小时查看应用',inspect:options.inspect,tipHost:options.tipHost,minuteUnit:'分',onSwipe:options.onSwipe});
    this.formatDate=options.formatDate??dateText;this.formatDuration=options.formatDuration??roundedDuration;
    this.colorApps=options.prefix==='usageDay';
    if(this.colorApps){
      this.deleteButton=document.createElement('button');this.deleteButton.type='button';this.deleteButton.className='usage-day-delete';this.deleteButton.textContent='删除当天数据';this.deleteButton.hidden=true;
      const hint=this.node('screenTimeHint'),footer=document.createElement('div');footer.className='usage-day-footer';hint.before(footer);footer.append(hint,this.deleteButton);
      this.deleteButton.onclick=()=>this.onDeleteDay?.(this.day);
    }
    this.getCache=options.getCache;this.cache=this.getCache();this.onDate=options.onDate;this.day=midnight(Date.now());this.dayToken=0;this.navToken=0;this.pkg=null;
  }
  close(){this.dayToken++;this.navToken++;this.cancelPress();this.hideTip();}
  async navigation(){
    const day=this.day,token=++this.navToken;this.node('screenTimeDate').textContent=this.formatDate(day);this.node('screenTimeDate').setAttribute('aria-label',dateText(day));
    this.node('screenTimePrev').disabled=true;this.node('screenTimeNext').disabled=true;
    try{
      const neighbors=neighboringDates(day,await this.getCache().neighbors(day));if(token!==this.navToken)return;
      this.previousDay=neighbors.previous;this.nextDay=neighbors.next;
      this.node('screenTimePrev').disabled=neighbors.previous===null;this.node('screenTimeNext').disabled=neighbors.next===null;
    }catch{if(token===this.navToken)this.previousDay=this.nextDay=null;}
  }
  changeDay(amount){const day=amount<0?this.previousDay:this.nextDay;if(Number.isFinite(day))this.onDate(day);}
  async display(day,pkg=null,label='',initial=null){
    const changed=day!==this.day||pkg!==this.pkg,token=++this.dayToken;this.day=day;this.pkg=pkg;this.label=label;this.cache=this.getCache();
    if(changed){this.hourDetails=null;this.selected=null;this.entry=null;this.data=null;this.cancelPress();this.hideTip();}
    this.host.hidden=false;if(this.deleteButton)this.deleteButton.hidden=!canDeleteUsageDay(day);this.navigation();
    if(!this.entry){this.drawEmpty();this.node('screenTimeTotal').textContent='—';this.node('screenTimeHint').textContent='正在读取当天缓存…';}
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
        this.node('screenTimeTotal').textContent='—';this.node('screenTimeHint').textContent='尚无已缓存的使用数据';return{apps:[],ranks};
      }
      const data=dailyView(entry);
      if(app){data.hours=app.ms;data.totalMs=app.ms.reduce((n,ms)=>n+ms,0);}
      if(ranks){
        data.appRanks=ranks;
        data.stacks=data.hours.map((ms,hour)=>usageSegments(ms,hourApps[hour]?.apps??[],ranks));
      }
      this.draw(data);if(data.coveredMs>0)this.node('screenTimeTotal').textContent=this.formatDuration(data.totalMs);
      if(overview)return{apps:overview.apps,ranks};
    }catch{if(token===this.dayToken)this.node('screenTimeHint').textContent='当天缓存暂不可用';}
  }
  select(hour){
    super.select(hour);if(!this.entry||this.entry.through===this.entry.dayStart)return;
    if(this.selected===null)this.node('screenTimeHint').textContent=this.data?.unknownMs>1000?'部分历史时段暂无数据':this.pkg?'当天的应用使用时长':'每日亮屏时长 · 长按小时查看应用';
    else this.setTimeHint(`${clock(this.selected)}—${clock(this.selected+1)}`,(this.data?.covered[this.selected]??0)>0?this.formatDuration(this.data.hours[this.selected]):'暂无分时数据');
  }
}
