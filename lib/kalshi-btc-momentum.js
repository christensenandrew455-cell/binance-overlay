"use strict";
// Experimental rule #93: traded-price mean reversion, not underlying BTC spot.
const {fixed}=require("./kalshi-pattern-execution");
const VERSION="btc-momentum-1m-15m-v1", RULE_ID=93, MAX_CONTRACTS=10;
const enabled=()=>process.env.KALSHI_BTC_MOMENTUM_ENABLED==="true";
const btc=t=>typeof t==="string"&&/^KXBTC15M-[A-Za-z0-9-]+$/.test(t);
const price=n=>Number.isSafeInteger(n)&&n>0&&n<10000;
function checkpoint(m,previous,target){
 const close=Date.parse(m?.closeTime), prevClose=Date.parse(previous?.closeTime);
 return btc(m?.ticker)&&btc(previous?.ticker)&&m.ticker!==previous.ticker&&
  Number.isSafeInteger(m.exchangeIndex)&&m.exchangeIndex>=0&&
  Number.isSafeInteger(target)&&target%60000===0&&close%900000===0&&
  prevClose===close-900000&&[420000,480000,540000,600000].includes(close-target);
}
// Only the final actual trade in the requested UTC second, not a quote or a
// later trade. Missing/ambiguous observations skip the signal.
function secondClose(page,ticker,target){
 if(!Array.isArray(page?.trades)||page.cursor)return null;
 const rows=page.trades.filter(x=>x.ticker===ticker&&Date.parse(x.created_time)>=target&&Date.parse(x.created_time)<target+1000);
 if(!rows.length)return null;
 // Parse micro/nanosecond suffix as well as milliseconds for deterministic order.
 const stamp=x=>{const s=x.created_time;const m=/^(.*?)(?:\.(\d+))?Z$/.exec(s);return m?m[1]+"."+((m[2]||"").padEnd(9,"0"))+"Z":null;};
 if(rows.some(x=>!stamp(x)))return null;
 rows.sort((a,b)=>stamp(b).localeCompare(stamp(a)));
 try{
  const n=fixed(rows[0].yes_price_dollars,4);
  if(!price(n)||rows.some(x=>stamp(x)===stamp(rows[0])&&fixed(x.yes_price_dollars,4)!==n))return null;
  return n;
 }catch{return null;}
}
async function tradeAt(kalshi,ticker,target){
 const params=new URLSearchParams({ticker,min_ts:String(target/1000),max_ts:String(target/1000+1),limit:"1000"});
 return secondClose(await kalshi("GET","/markets/trades?"+params.toString()),ticker,target);
}
function matchPrices(current,prior,previous){
 if(![current,prior,previous].every(price))return null;
 for(const side of ["YES","NO"]){
  const p=side==="YES"?current:10000-current;
  const a=side==="YES"?prior:10000-prior;
  const b=side==="YES"?previous:10000-previous;
  if(p>=2000&&p<4000&&a-p>=1000&&b-p>=1000)return {side,signalUnits:p};
 }
 return null;
}
function momentumEvidence(q,id,mirrored){
 const e=q?.momentum;
 if(id!==RULE_ID||typeof mirrored!=="boolean"||!e||
    !checkpoint(q,{ticker:e.previousTicker,closeTime:e.previousCloseTime},e.target)||
    !Number.isSafeInteger(q.observedAt)||q.observedAt<e.target+1000||q.observedAt>e.target+6000||
    !price(q.yesBid)||!price(q.yesAsk)||q.yesBid>=q.yesAsk)return null;
 const match=matchPrices(e.current,e.prior,e.previous);
 if(!match||(match.side==="NO")!==mirrored)return null;
 const ask=mirrored?10000-q.yesBid:q.yesAsk;
 // Avoid crossing more than the tested one-cent premium over signal.
 const cap=Math.min(match.signalUnits+100,4000);
 if(ask<2000||ask>cap)return null;
 return {id,mirrored,side:match.side,limitUnits:ask,capUnits:cap,signalUnits:match.signalUnits};
}
module.exports={VERSION,RULE_ID,MAX_CONTRACTS,enabled,checkpoint,secondClose,tradeAt,matchPrices,momentumEvidence};
