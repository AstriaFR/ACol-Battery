export const DEFAULT_SETTINGS=Object.freeze({deletePct:1,hidePct:10,energyWh:19,capacityAh:5,voltageMin:3.00,voltageMax:4.50,tempMin:20,tempMax:40,screenOnMinutes:2,screenOffMinutes:30,fastSeconds:1,fastAutoOff:true,chargeSeconds:3,performanceSeconds:1,gaugeIntervalOverride:false});
export const settingsKeys=Object.keys(DEFAULT_SETTINGS);
export const settingSlots=['deletePct','hidePct','capacityAh',null,'voltageMin','voltageMax','tempMin','tempMax','screenOnMinutes','screenOffMinutes','fastSeconds','fastAutoOff','chargeSeconds','performanceSeconds','energyWh','gaugeIntervalOverride'];
export let chartSettings={...DEFAULT_SETTINGS};
export function setChartSettings(value){chartSettings={...DEFAULT_SETTINGS,...value};}
export function encodeSettings(value){
  const finite=v=>typeof v==='number'&&Number.isFinite(v);
  const step=(v,n)=>Math.abs(v*n-Math.round(v*n))<1e-7;
  const integer=(v,lo,hi)=>finite(v)&&Number.isInteger(v)&&v>=lo&&v<=hi;
  if(!integer(value.deletePct,0,40)||!integer(value.hidePct,0,80))throw Error('删除或隐藏百分比无效。');
  if(value.energyWh!==null&&(!finite(value.energyWh)||value.energyWh<0||value.energyWh>100||!step(value.energyWh,100)))throw Error('默认能量量程无效。');
  if(!finite(value.capacityAh)||value.capacityAh<.01||value.capacityAh>20||!step(value.capacityAh,100))throw Error('容量数值无效。');
  if(![value.voltageMin,value.voltageMax].every(v=>finite(v)&&v>=0&&v<=5&&step(v,100))||value.voltageMin>=value.voltageMax)throw Error('电压数值无效，且下限须小于上限。');
  if(![value.tempMin,value.tempMax].every(v=>integer(v,-20,100))||value.tempMin>=value.tempMax)throw Error('温度数值无效，且下限须小于上限。');
  if(!integer(value.screenOnMinutes,1,10)||!integer(value.screenOffMinutes,1,120))throw Error('记录间隔超出范围，仅限整数。');
  if(!finite(value.chargeSeconds)||value.chargeSeconds<1||value.chargeSeconds>10||!step(value.chargeSeconds,10))throw Error('充电间隔为 1.0–10.0 秒，步进 0.1 秒。');
  for(const [seconds,name] of [[value.fastSeconds,'功耗'],[value.performanceSeconds,'性能']]){
    if(!finite(seconds)||seconds<0.5||seconds>20||!step(seconds,10))throw Error(`${name}采样间隔为 0.5–20.0 秒，步进 0.1 秒。`);
  }
  if(typeof value.fastAutoOff!=='boolean')throw Error('自动关闭设置无效。');
  if(typeof value.gaugeIntervalOverride!=='boolean')throw Error('电流计间隔覆盖设置无效。');
  // Slot 3 is reserved for compatibility with existing settings files.
  return[value.deletePct,value.hidePct,Math.round(value.capacityAh*100),1,Math.round(value.voltageMin*100),Math.round(value.voltageMax*100),value.tempMin+20,value.tempMax+20,value.screenOnMinutes,value.screenOffMinutes,value.fastSeconds,value.fastAutoOff?1:0,value.chargeSeconds,value.performanceSeconds,value.energyWh===null?10001:Math.round(value.energyWh*100),value.gaugeIntervalOverride?1:0];
}
