import{recordFast}from'./record-display.js';

/** Read saved screen spans for discharge voltage and optional projection. */
export class ScreenOffOverlay{
  constructor(chart,api,visible,onError){
    this.chart=chart;this.api=api;this.visible=visible;this.onError=onError;this.close();
  }
  close(){
    this.generation=(this.generation??0)+1;this.id=null;this.key=null;this.target=null;this.pending=null;
    this.chart.screenOffSpans=[];this.chart.screenTransitions=null;
  }
  stamp(record,version){
    const settled=Number.isFinite(version)?`stats:${version}`:`end:${record.end_elapsed}`;
    return `${record.id}:${record.start_wall}:${settled}:${record.active}`;
  }
  update(record,version,initial=null){
    if(this.id!==record.id){this.close();this.id=record.id;}
    const key=this.stamp(record,version);this.target={record,version,key};
    const ordinary=!recordFast(record),projection=()=>this.chart.enabled.has('screenOff');
    if(record.kind!=='discharge'||!ordinary&&!projection()||!this.visible()||this.key===key||this.pending)return;
    const pending={key,generation:this.generation};this.pending=pending;
    const read=()=>pending.generation===this.generation?this.api('screen_off_spans',record.id):null;
    const result=initial?initial.then(data=>
      data.appRevision===(record.app_revision??0)&&data.endElapsed===record.end_elapsed?data:read(),read):read();
    result.then(data=>{
      if(!data||pending.generation!==this.generation)return;
      this.key=key;this.chart.screenOffSpans=data.spans??[];this.chart.screenTransitions=data.transitions??null;
      const voltage=ordinary&&this.chart.enabled.has('voltage');
      if((projection()||voltage)&&this.visible())this.chart.draw();
    }).catch(error=>{
      if(pending.generation===this.generation&&projection()&&this.visible())this.onError?.(`息屏时段读取失败：${error.message}`);
    }).finally(()=>{
      if(this.pending!==pending)return;this.pending=null;
      // A minute may have settled while the previous foreground request was in flight.
      if(this.target&&this.target.key!==key)this.update(this.target.record,this.target.version);
    });
  }
}
