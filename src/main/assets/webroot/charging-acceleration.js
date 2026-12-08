const maxCurrentKey='charge_thermal_max_current',ppsMaxCurrentKey='charge_thermal_pps_max_current';
const minTarget=380,maxTarget=450,targetStep=10;

export function createChargingCard(card,keypad,write){
  const $=id=>card.querySelector('#'+id);
  const thermalToggle=$('advancedThermalEnable'),thermalTarget=$('advancedThermalTarget'),thermalStatus=$('advancedThermalStatus');
  const thermalLower=$('advancedThermalLower'),thermalRaise=$('advancedThermalRaise');
  const thermalMaxCurrent=$('advancedThermalMaxCurrent'),thermalPpsMaxCurrent=$('advancedThermalPpsMaxCurrent');
  const thermalMetrics=$('advancedThermalMetrics'),thermalCoolDown=$('advancedThermalCoolDown'),thermalErrorText=$('advancedThermalError');

  let thermal,enabled=false,applying=false,thermalPending='',thermalError='';

  const temperature=value=>`${value/10} ℃`;
  const current=value=>Number.isFinite(value)?`${(value/1000).toFixed(2)} A`:'—';
  const thermalReadings=[
    ['batteryTemperature','电池温度',temperature],
    ['shellTemperature','壳温',temperature],
    ['highestCellMv','最高单芯电压',value=>`${(value/1000).toFixed(3)} V`],
    ['currentPair','电池电流 / 设定电流',value=>value]
  ].map(([key,label,format])=>{
    const row=document.createElement('div'),name=document.createElement('dt'),value=document.createElement('dd');
    name.textContent=label;
    row.append(name,value);
    thermalMetrics.append(row);
    return {key,format,value};
  });

  function render(snapshot,busy,loadError){
    thermal=snapshot;
    applying=busy;
    if(typeof thermal?.enabled==='boolean')enabled=thermal.enabled;
    const available=thermal?.available===true;
    const hasTarget=Number.isFinite(thermal?.target);
    thermalToggle.checked=enabled;
    thermalToggle.disabled=applying||!hasTarget||!available&&!enabled;
    thermalLower.disabled=applying||!available||!hasTarget||thermal.target<=minTarget;
    thermalRaise.disabled=applying||!available||!hasTarget||thermal.target>=maxTarget;
    const targetText=hasTarget?temperature(thermal.target):'—';
    if(thermalTarget.textContent!==targetText)thermalTarget.textContent=targetText;
    const hasPpsMaxCurrent=Number.isFinite(thermal?.ppsMaxCurrent);
    thermalPpsMaxCurrent.disabled=applying||!available||!hasPpsMaxCurrent;
    const ppsMaxCurrentText=hasPpsMaxCurrent?`${(thermal.ppsMaxCurrent/1000).toFixed(1)} A`:'—';
    if(thermalPpsMaxCurrent.textContent!==ppsMaxCurrentText)thermalPpsMaxCurrent.textContent=ppsMaxCurrentText;
    const hasMaxCurrent=Number.isFinite(thermal?.maxCurrent);
    thermalMaxCurrent.disabled=applying||!available||!hasMaxCurrent;
    const maxCurrentText=hasMaxCurrent?`${(thermal.maxCurrent/1000).toFixed(1)} A`:'—';
    if(thermalMaxCurrent.textContent!==maxCurrentText)thermalMaxCurrent.textContent=maxCurrentText;

    let message='已关闭',tone='idle';
    if(thermalPending){message=thermalPending;tone='working';}
    else if(loadError){message='充电状态读取失败';tone='paused';}
    else if(!thermal)message='正在读取充电状态…';
    else if(thermal?.recovering){message='已关闭，正在恢复厂商策略';tone='working';}
    else if(!available)message=thermal.unavailableReason||'充电接口不可用';
    else if(enabled){
      message=thermal.status||'已开启，等待充电状态';
      tone=message.endsWith('暂停充电')?'paused':'active';
    }
    if(thermalStatus.textContent!==message)thermalStatus.textContent=message;
    if(thermalStatus.getAttribute('data-state')!==tone)thermalStatus.setAttribute('data-state',tone);
    const failure=thermalError||(thermal?.recovering?thermal.status:'')||'';
    if(thermalErrorText.textContent!==failure)thermalErrorText.textContent=failure;
    thermalErrorText.hidden=!failure;

    thermalMetrics.hidden=!enabled;
    if(enabled)for(const {key,format,value} of thermalReadings){
      const reading=thermal?.[key];
      const formatted=key==='currentPair'?`${current(thermal?.batteryCurrent)} / ${current(thermal?.setCurrent)}`:
        Number.isFinite(reading)?format(reading):'—';
      if(value.textContent!==formatted)value.textContent=formatted;
    }
    const coolDownText=thermal?.coolDownStatus||'';
    if(thermalCoolDown.textContent!==coolDownText)thermalCoolDown.textContent=coolDownText;
    thermalCoolDown.hidden=!coolDownText;
  }

  function change(enabled,target,maxCurrent,ppsMaxCurrent){
    if(!thermal||applying)return Promise.resolve(false);
    thermalError='';
    thermalPending=enabled!==thermal.enabled?(enabled?'正在启用…':'正在关闭…'):
      maxCurrent===undefined&&ppsMaxCurrent===undefined?'正在调整目标温度…':'正在调整最大电流…';
    const args=[enabled?1:0,target];
    if(maxCurrent!==undefined||ppsMaxCurrent!==undefined)args.push(maxCurrent??thermal.maxCurrent);
    if(ppsMaxCurrent!==undefined)args.push(ppsMaxCurrent);
    return write(args,error=>{thermalError=error.message||'充电加速设置失败。';},()=>{thermalPending='';});
  }

  thermalToggle.onchange=()=>{
    if(!thermalToggle.disabled)void change(thermalToggle.checked,thermal.target);
  };
  thermalLower.onclick=()=>shiftTarget(-targetStep);
  thermalRaise.onclick=()=>shiftTarget(targetStep);
  thermalPpsMaxCurrent.onclick=()=>openCurrentEditor(true,true);
  thermalMaxCurrent.onclick=()=>openCurrentEditor(true,false);

  function shiftTarget(step){
    if(!thermal?.available)return;
    const target=thermal.target+step;
    if(target>=minTarget&&target<=maxTarget)void change(thermal.enabled,target);
  }

  function openCurrentEditor(push,pps){
    const button=pps?thermalPpsMaxCurrent:thermalMaxCurrent;
    if(button.disabled)return;
    const key=pps?ppsMaxCurrentKey:maxCurrentKey,maxTenths=pps?70:120;
    const currentValue=pps?thermal.ppsMaxCurrent:thermal.maxCurrent;
    const rangeText=pps?'3.0–7.0 A，步进 0.1 A':'3.0–12.0 A，步进 0.1 A';
    const title=pps?'PPS 最大电流':'UFCS/SVOOC 最大电流';
    keypad.openEditor({
      key,draft:(currentValue/1000).toFixed(1),decimal:true,digits:1,
      commit:async value=>{
        const tenths=Math.round(value*10);
        if(tenths<30||tenths>maxTenths||value!==tenths/10)throw Error(`请输入 ${rangeText}。`);
        if(!thermal?.available)throw Error('充电接口不可用。');
        if(currentValue===tenths*100)return true;
        if(!await (pps?change(thermal.enabled,thermal.target,undefined,tenths*100):change(thermal.enabled,thermal.target,tenths*100)))
          throw Error(thermalError||'充电加速设置失败。');
        return true;
      }
    },title,'A',rangeText,push?{page:'advanced',keypad:true,key}:null);
  }

  return {
    render,
    clearError(){thermalError='';},
    restoreEditor(key){
      if(key===maxCurrentKey)openCurrentEditor(false,false);
      else if(key===ppsMaxCurrentKey)openCurrentEditor(false,true);
    }
  };
}
