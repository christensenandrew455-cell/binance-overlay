"use strict";
const {COINS,coinForTicker}=require("./kalshi-pattern-schedule");
const PERIOD=900000;
function marketPath(coin,target,now){
 if(!COINS.includes(coin)||!Number.isSafeInteger(now))return null;
 const base="/markets?series_ticker=KX"+coin+"15M";
 if(target===undefined)return base+"&status=open&limit=100";
 const next=(Math.floor(now/PERIOD)+2)*PERIOD;
 if(!Number.isSafeInteger(target)||target!==next)return null;
 // API close-time filters are exclusive. Do not use status=open for future markets.
 return base+"&min_close_ts="+(target/1000-1)+"&max_close_ts="+(target/1000+1)+"&limit=100";
}
function selectMarket(raw,coin,target,now){
 if(!Array.isArray(raw?.markets)||raw.cursor||!Number.isSafeInteger(now))return null;
 const matches=raw.markets.filter(m=>{
  const close=Date.parse(m.close_time);
  if(coinForTicker(m.ticker)!==coin||!Number.isFinite(close)||!Number.isSafeInteger(m.exchange_index)||m.exchange_index<0)return false;
  if(target===undefined)return ["active","open"].includes(m.status)&&close-PERIOD<=now&&close>now;
  return close===target&&close>now&&["initialized","inactive","active","open"].includes(m.status);
 });
 return matches.length===1?matches[0]:null;
}
// An aligned prefetch target can become the current close in transit.
function rolloverMiss(coin,target,now){
 return COINS.includes(coin)&&Number.isSafeInteger(now)&&Number.isSafeInteger(target)&&
 now%PERIOD<=10000&&target===(Math.floor(now/PERIOD)+1)*PERIOD;
}
module.exports={marketPath,selectMarket,rolloverMiss};
