import{recordFast,valid}from'./record-display.js';

export const fullRecordEnd=Number.MAX_SAFE_INTEGER,previewBudget=1200;
const curveAction='detail_curve';

// A page may still be importing its UI when a fast read succeeds or fails.
export function startPageRead(promise){
  promise.catch(()=>{});
  return promise;
}

export function prepareRecordDetail(api,id,record){
  const curve=startPageRead(api(curveAction,id,0,fullRecordEnd,previewBudget));
  const discharge=record?.id===id&&record.kind==='discharge';
  const game=discharge&&recordFast(record);
  return{
    curve,
    usage:discharge?startPageRead(api('settle_usage',id)):null,
    performance:game?startPageRead(api('performance',id,0,600)):null,
    screenOff:discharge&&!game?startPageRead(api('screen_off_spans',id)):null
  };
}

export async function readRecordDetail(api,id,from,to,budget,cancelled=()=>false,first=null,onRecord){
  const action=first?curveAction:'detail';
  const data=await (first??api(action,id,from,to,budget));
  if(cancelled())return null;
  onRecord?.(data.record);
  const points=[...data.points],end=Math.min(to,data.record.end_elapsed-data.record.start_elapsed);
  let after=data.nextAfter;
  while(valid(after)){
    const page=await api(action,id,from,end,budget,after);
    if(cancelled())return null;
    if(valid(page.nextAfter)&&page.nextAfter<=after)throw Error('曲线分页未前进');
    points.push(...page.points);after=page.nextAfter;
  }
  return{...data,nextAfter:after,points};
}
