const prefix='battery_curves.legend.';
const defaults={charge:['current','voltage','power','temp'],discharge:['rm','pct','voltage','power','temp','energy'],game:['rm','pct','voltage','power','temp','energy']};
export function loadSelection(kind,available){
  const allowed=new Set(available);
  try{
    const stored=JSON.parse(localStorage.getItem(prefix+kind));
    if(Array.isArray(stored)){
      if(kind==='discharge'&&allowed.has('temp')&&localStorage.getItem('battery_curves.discharge_temp_default_v1')!=='1'){
        if(!stored.includes('temp'))stored.push('temp');
        localStorage.setItem(prefix+kind,JSON.stringify(stored));localStorage.setItem('battery_curves.discharge_temp_default_v1','1');
      }
      if(kind==='game'&&allowed.has('temp')&&localStorage.getItem('battery_curves.game_temp_default_v1')!=='1'){
        if(!stored.includes('temp'))stored.push('temp');
        localStorage.setItem(prefix+kind,JSON.stringify(stored));localStorage.setItem('battery_curves.game_temp_default_v1','1');
      }
      return new Set(stored.filter(key=>allowed.has(key)));
    }
  }catch{}
  if(kind==='discharge'&&available.includes('temp'))try{localStorage.setItem('battery_curves.discharge_temp_default_v1','1');}catch{}
  if(kind==='game'&&available.includes('temp'))try{localStorage.setItem('battery_curves.game_temp_default_v1','1');}catch{}
  return new Set((defaults[kind]??[]).filter(key=>allowed.has(key)));
}
export function saveSelection(kind,enabled,available){
  try{localStorage.setItem(prefix+kind,JSON.stringify(available.filter(key=>enabled.has(key))));return true;}
  catch{return false;}
}
const favoritesKey='battery_curves.favorites.v1';
export function loadFavorites(){
  try{
    const stored=JSON.parse(localStorage.getItem(favoritesKey));
    if(Array.isArray(stored))return new Set(stored.filter(id=>Number.isSafeInteger(id)&&id>0));
  }catch{}
  return new Set();
}
export function saveFavorites(ids){
  try{localStorage.setItem(favoritesKey,JSON.stringify([...ids].filter(id=>Number.isSafeInteger(id)&&id>0).sort((a,b)=>a-b)));return true;}
  catch{return false;}
}
export function isFavoriteRecord(id){
  return Number.isSafeInteger(id)&&id>0&&loadFavorites().has(id);
}
export function toggleFavoriteRecord(id){
  if(!Number.isSafeInteger(id)||id<=0)return false;
  const ids=loadFavorites();
  const next=!ids.has(id);
  if(next)ids.add(id);else ids.delete(id);
  saveFavorites(ids);
  return next;
}
export function removeFavoriteRecord(id){
  if(!Number.isSafeInteger(id)||id<=0)return false;
  const ids=loadFavorites();
  if(!ids.delete(id))return false;
  saveFavorites(ids);
  return true;
}
