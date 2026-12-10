let sequence=0;
// Only an explicit response from the page may allow the Activity to exit.
window.__acoBack=()=> 'wait';
export function cancelTopDialog(){
  const dialogs=[...document.querySelectorAll('dialog[open]')];
  const dialog=document.activeElement?.closest('dialog[open]')||dialogs.at(-1);
  if(!dialog)return false;
  const event=new Event('cancel',{cancelable:true});dialog.dispatchEvent(event);
  if(!event.defaultPrevented)dialog.close();
  return true;
}
const page=`${Date.now().toString(16)}-${Math.random().toString(16).slice(2,10)}`;
const pending=new Map();
class Emitter{constructor(){this.listeners=new Map();}on(name,handler){const list=this.listeners.get(name)||[];list.push(handler);this.listeners.set(name,list);return this;}emit(name,value){for(const handler of this.listeners.get(name)||[])handler(value);}}
function send(command,stream=false){
  if(stream){
    const id=`${page}-${(++sequence).toString(16)}`;
    const child=new Emitter();child.stdout=new Emitter();child.stderr=new Emitter();pending.set(id,{child});
    queueMicrotask(()=>{try{AcoNative.post(JSON.stringify({id,command,stream:true}));}catch{pending.delete(id);child.emit('error',Error('root 连接不可用，请重新打开 App。'));}});return child;
  }
  return request((id,expiresAt)=>AcoNative.post(JSON.stringify({id,command,stream:false,expiresAt})));
}
function request(submit){
  const id=`${page}-${(++sequence).toString(16)}`;
  return new Promise((resolve,reject)=>{
    const timeout=10000,expiresAt=Date.now()+timeout;
    const timer=setTimeout(()=>{pending.delete(id);reject(Error('操作超时，请重试。'));},timeout);pending.set(id,{resolve,reject,timer});
    try{submit(id,expiresAt);}catch{clearTimeout(timer);pending.delete(id);reject(Error('root 连接不可用，请重新打开 App。'));}
  });
}
window.__acoDeliver=message=>{
  if(message.event==='disconnected'){
    for(const item of pending.values()){if(item.child)item.child.emit('error',Error('root 连接已断开，请重新打开 App。'));else{clearTimeout(item.timer);item.reject(Error('root 连接已断开，请重新打开 App。'));}}pending.clear();return;
  }
  const item=pending.get(message.id);if(!item)return;
  if(item.child){
    if(message.event==='stdout')item.child.stdout.emit('data',message.data);
    else if(message.event==='stderr')item.child.stderr.emit('data',message.data);
    else if(message.event==='exit'||message.event==='error'){pending.delete(message.id);item.child.emit(message.event,message.event==='error'?Error(message.message):message.code);}
  }else if(message.event==='result'||message.event==='error'){
    pending.delete(message.id);clearTimeout(item.timer);
    if(message.event==='error')item.reject(Error(message.message||'操作失败。'));else item.resolve({errno:message.errno,stdout:message.stdout||'',stderr:message.stderr||''});
  }
};
export function exec(command){return send(command);}
export async function readRecordListCache(key){
  const bridge=window.AcoNative;
  if(typeof bridge?.requestRecordListCache!=='function')return '';
  try{return (await request(id=>bridge.requestRecordListCache(id,key))).stdout;}
  catch{return '';}
}
export function validateApiArgs(action,args){
  if(action==='set_monitor_order'){
    if(args.length!==1||!/^[1-8]{8}$/.test(String(args[0])))throw Error('性能监视器显示顺序无效。');
    return;
  }
  if(action==='set_setting'){
    const [slot,value,prune]=args,decimal=slot===10||slot===12||slot===13;
    if(args.length!==3||!/^\d{1,2}$/.test(String(slot))||!(decimal?/^\d{1,2}(?:\.\d)?$/:/^\d{1,5}$/).test(String(value))||!/^[01]$/.test(String(prune)))throw Error('设置参数无效');
    return;
  }
  if(action==='set_advanced_auto_restore'){
    if(args.length!==1||!/^[01]$/.test(String(args[0])))throw Error('参数无效');
    return;
  }
  if(action==='set_charging_mode'){
    if(args.length!==1||!/^[0-3]$/.test(String(args[0])))throw Error('参数无效');
    return;
  }
  if(action==='set_oplus_vote'){
    if(args.length!==2||!/^[A-Z_]+$/.test(String(args[0]))||!/^(?:-?\d{1,5}|stock)$/.test(String(args[1])))throw Error('参数无效');
    return;
  }
  if(action==='daily_usage'){
    if(args.length!==3||args.slice(0,2).some(a=>!/^\d+$/.test(String(a)))||!/^[A-Za-z0-9_-]{1,4096}$/.test(String(args[2])))throw Error('使用情况参数无效');
    return;
  }
  for(const [index,arg] of args.entries()){
    if(action==='live'&&index===1&&String(arg)==='-1')continue;
    if(action==='list'&&args.length===8&&index===7){
      if(!/^(?:0|[1-9]\d{0,15}(?:,[1-9]\d{0,15}){0,199})$/.test(String(arg)))throw Error('收藏记录参数无效');
      continue;
    }
    const format=action==='set_settings'&&(index===10||index===12||index===13)?/^\d{1,2}(?:\.\d)?$/:/^\d+$/;
    if(!format.test(String(arg)))throw Error('参数无效');
  }
}
export function spawn(command,args=[]){return send([command,...args].join(' '),true);}
export function fullScreen(enabled){AcoNative.fullScreen(!!enabled);}
export function requestDischargeNotificationPermission(){
  return new Promise(resolve=>{
    const finish=allowed=>{delete window.__acoDischargeNotificationPermission;resolve(allowed);};
    window.__acoDischargeNotificationPermission=finish;
    try{AcoNative.requestDischargeNotificationPermission();}catch{finish(false);}
  });
}
const pendingIcons=new Map();
window.__acoAppIcons=(id,icons)=>{
  const item=pendingIcons.get(id);if(!item)return;
  pendingIcons.delete(id);clearTimeout(item.timer);
  item.resolve(icons&&typeof icons==='object'?icons:{});
};
export function readAppIcons(packages){
  if(!Array.isArray(packages)||!packages.length)return Promise.resolve({});
  if(typeof window.AcoNative?.requestAppIcons==='function'){
    const id=`${page}-${(++sequence).toString(16)}`;
    return new Promise(resolve=>{
      const timer=setTimeout(()=>{pendingIcons.delete(id);resolve({});},10000);
      pendingIcons.set(id,{resolve,timer});
      try{window.AcoNative.requestAppIcons(id,JSON.stringify(packages));}
      catch{clearTimeout(timer);pendingIcons.delete(id);resolve({});}
    });
  }
  try{return Promise.resolve(JSON.parse(window.AcoNative?.appIcons?.(JSON.stringify(packages))||'{}')||{});}
  catch{return Promise.resolve({});}
}
