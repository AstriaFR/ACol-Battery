const maxCurrentKey='charge_thermal_max_current',ppsMaxCurrentKey='charge_thermal_pps_max_current';
const maxVoltageKey='charge_thermal_max_voltage',ppsMaxVoltageKey='charge_thermal_pps_max_voltage';
const minTarget=380,maxTarget=450,targetStep=10;

export function createChargingCard(card,keypad,write){
  const $=id=>card.querySelector('#'+id);
  const thermalToggle=$('advancedThermalEnable'),thermalTarget=$('advancedThermalTarget'),thermalStatus=$('advancedThermalStatus');
  const thermalLower=$('advancedThermalLower'),thermalRaise=$('advancedThermalRaise');
  const thermalMaxCurrent=$('advancedThermalMaxCurrent'),thermalPpsMaxCurrent=$('advancedThermalPpsMaxCurrent');
  const thermalMaxVoltage=$('advancedThermalMaxVoltage'),thermalPpsMaxVoltage=$('advancedThermalPpsMaxVoltage');
  const thermalMetrics=$('advancedThermalMetrics'),thermalCoolDown=$('advancedThermalCoolDown'),thermalErrorText=$('advancedThermalError');

  let thermal,enabled=false,applying=false,thermalPending='',thermalError='';

  const temperature=value=>Number.isFinite(value)?`${value/10} ℃`:'—';
  const current=value=>Number.isFinite(value)?`${(value/1000).toFixed(2)} A`:'—';
  const power=value=>Number.isFinite(value)?`${Math.abs(value)<1?value.toFixed(2):value.toPrecision(3)} W`:'—';
  const thermalReadings=[
    ['tempPair','电池温度 / 壳温',value=>value],
    ['highestCellMv','最高单芯电压',value=>`${(value/1000).toFixed(3)} V`],
    ['currentPair','电池电流 / 设定电流',value=>value],
    ['batteryPower','充电功率',power]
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
    const voltageLocked=thermal?.voltageLocked===true;
    const hasPpsMaxVoltage=Number.isFinite(thermal?.ppsMaxVoltage);
    thermalPpsMaxVoltage.disabled=applying||!available||!hasPpsMaxVoltage||voltageLocked;
    const ppsMaxVoltageText=hasPpsMaxVoltage?`${(thermal.ppsMaxVoltage/1000).toFixed(2)} V`:'—';
    if(thermalPpsMaxVoltage.textContent!==ppsMaxVoltageText)thermalPpsMaxVoltage.textContent=ppsMaxVoltageText;
    const hasMaxVoltage=Number.isFinite(thermal?.maxVoltage);
    thermalMaxVoltage.disabled=applying||!available||!hasMaxVoltage||voltageLocked;
    const maxVoltageText=hasMaxVoltage?`${(thermal.maxVoltage/1000).toFixed(2)} V`:'—';
    if(thermalMaxVoltage.textContent!==maxVoltageText)thermalMaxVoltage.textContent=maxVoltageText;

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
      const formatted=key==='tempPair'?`${temperature(thermal?.batteryTemperature)} / ${temperature(thermal?.shellTemperature)}`:
        key==='currentPair'?`${current(thermal?.batteryCurrent)} / ${current(thermal?.setCurrent)}`:
        key==='batteryPower'?power(reading):
        Number.isFinite(reading)?format(reading):'—';
      if(value.textContent!==formatted)value.textContent=formatted;
    }
    const coolDownText=thermal?.coolDownStatus||'';
    if(thermalCoolDown.textContent!==coolDownText)thermalCoolDown.textContent=coolDownText;
    thermalCoolDown.hidden=!coolDownText;
  }

  function change(enabled,target,maxCurrent,ppsMaxCurrent,maxVoltage,ppsMaxVoltage){
    if(!thermal||applying)return Promise.resolve(false);
    thermalError='';
    const adjustingVoltage=maxVoltage!==undefined||ppsMaxVoltage!==undefined;
    thermalPending=enabled!==thermal.enabled?(enabled?'正在启用…':'正在关闭…'):
      adjustingVoltage?'正在调整极限电压…':
      maxCurrent===undefined&&ppsMaxCurrent===undefined?'正在调整目标温度…':'正在调整最大电流…';
    const args=[enabled?1:0,target];
    if(maxCurrent!==undefined||ppsMaxCurrent!==undefined||adjustingVoltage)args.push(maxCurrent??thermal.maxCurrent);
    if(ppsMaxCurrent!==undefined||adjustingVoltage)args.push(ppsMaxCurrent??thermal.ppsMaxCurrent);
    if(adjustingVoltage)args.push(maxVoltage??thermal.maxVoltage);
    if(ppsMaxVoltage!==undefined)args.push(ppsMaxVoltage);
    return write(args,error=>{thermalError=error.message||'充电加速设置失败。';},()=>{thermalPending='';});
  }

  thermalToggle.onchange=()=>{
    if(!thermalToggle.disabled)void change(thermalToggle.checked,thermal.target);
  };
  thermalLower.onclick=()=>shiftTarget(-targetStep);
  thermalRaise.onclick=()=>shiftTarget(targetStep);
  thermalPpsMaxCurrent.onclick=()=>openCurrentEditor(true,true);
  thermalMaxCurrent.onclick=()=>openCurrentEditor(true,false);
  thermalPpsMaxVoltage.onclick=()=>openVoltageEditor(true,true);
  thermalMaxVoltage.onclick=()=>openVoltageEditor(true,false);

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
    const rangeText=pps?'3.0–7.0 A':'3.0–12.0 A';
    const title=pps?'PPS 最大电流':'UFCS/SVOOC 最大电流';
    keypad.openEditor({
      key,draft:(currentValue/1000).toFixed(1),decimal:true,digits:1,
      commit:async value=>{
        const tenths=Math.round(value*10);
        if(tenths<30||tenths>maxTenths||value!==tenths/10)throw Error(`请输入 ${rangeText}，步进 0.1 A。`);
        if(!thermal?.available)throw Error('充电接口不可用。');
        if(currentValue===tenths*100)return true;
        if(!await (pps?change(thermal.enabled,thermal.target,undefined,tenths*100):change(thermal.enabled,thermal.target,tenths*100)))
          throw Error(thermalError||'充电加速设置失败。');
        return true;
      }
    },title,'A',rangeText+'\n步进 0.1 A',push?{page:'advanced',keypad:true,key}:null);
  }

  function openVoltageEditor(push,pps){
    const button=pps?thermalPpsMaxVoltage:thermalMaxVoltage;
    if(button.disabled)return;
    const key=pps?ppsMaxVoltageKey:maxVoltageKey,maxHundredths=pps?451:458;
    const currentValue=pps?thermal.ppsMaxVoltage:thermal.maxVoltage;
    const rangeText=pps?'4.47–4.51 V':'4.47–4.58 V';
    const title=pps?'PPS 极限电压':'UFCS/SVOOC 极限电压';
    keypad.openEditor({
      key,draft:(currentValue/1000).toFixed(2),decimal:true,digits:2,
      commit:async value=>{
        const hundredths=Math.round(value*100);
        if(hundredths<447||hundredths>maxHundredths||Math.abs(value-hundredths/100)>1e-9)throw Error(`请输入 ${rangeText}，步进 0.01 V。`);
        if(!thermal?.available)throw Error('充电接口不可用。');
        if(thermal?.voltageLocked)throw Error('实际开始加速后不可调整极限电压。');
        const mv=hundredths*10;
        if(currentValue===mv)return true;
        if(!await (pps?change(thermal.enabled,thermal.target,undefined,undefined,undefined,mv):change(thermal.enabled,thermal.target,undefined,undefined,mv)))
          throw Error(thermalError||'充电加速设置失败。');
        return true;
      }
    },title,'V',rangeText+'\n步进 0.01 V',push?{page:'advanced',keypad:true,key}:null);
  }

  return {
    render,
    clearError(){thermalError='';},
    restoreEditor(key){
      if(key===maxCurrentKey)openCurrentEditor(false,false);
      else if(key===ppsMaxCurrentKey)openCurrentEditor(false,true);
      else if(key===maxVoltageKey)openVoltageEditor(false,false);
      else if(key===ppsMaxVoltageKey)openVoltageEditor(false,true);
    }
  };
}
