import{isoWeek,firstUsageWeek,calendarMonth,firstUsageMonth}from'./usage-calendar.js';
export const usageRoots={'usage-day':'usageDetail','usage-week':'usageWeekDetail','usage-month':'usageMonthDetail','usage-app':'usageAppDetail','usage-app-week':'usageAppWeekDetail'};
export const usagePages=new Set(Object.keys(usageRoots));
export function readUsagePage(cache,{page,day,pkg}){
  if(page==='usage-day')return cache.dayOverview(day);
  if(page==='usage-app')return Promise.all([cache.getHours(day),cache.getAppHours(day,pkg),null]);
  if(page==='usage-month'){
    const month=calendarMonth(day);
    return cache.monthlyOverview?cache.monthlyOverview(month.start,month.end):cache.summaries(month.start,month.end,31).then(summaries=>({summaries,apps:[]}));
  }
  const week=isoWeek(day);
  return page==='usage-app-week'?cache.weeklyApp(week.start,week.end,pkg):cache.weeklyOverview(week.start,week.end);
}
// Page switching replaces the current date; opening another page pushes native
// history. Both header Back and system Back consume that same browser history.
export function usageState(input){
  let day=Number(input.day);
  if(input.page.endsWith('week')){let week=isoWeek(day);if(week.year<2026)week=firstUsageWeek();day=week.start;}
  if(input.page==='usage-month'){let month=calendarMonth(day);if(month.year<2026)month=firstUsageMonth();day=month.start;}
  const state={page:input.page,day};
  if(input.page==='usage-app'||input.page==='usage-app-week'){state.pkg=input.pkg;state.label=input.label||input.pkg;}
  return state;
}
