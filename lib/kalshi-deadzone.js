"use strict";
// Andrew's reverse trailing system (approved 2026-12-19, replaces
// 35/40/45 dead zone entirely): first side to hit 20c locks; first buy
// cross up 40c; holding sell when bid <= peak-so-far-5c (peak starts at
// buy price, so initial sell line is buy-5); after sell track low ask,
// buy back when ask >= low+3c and ask <90c (normal cross-up-40 rebuy
// also fires first if it comes first, as in the $1353 model); repeat.
// Units are 1/10000 dollar. BTC 15m only.
const VERSION="btc-reverse-trail5-buy3-cap90-v5",RULE_ID=95;
const HIT_UNITS=2000,BUY_UNITS=4000,TRAIL_UNITS=500,REVERSE_UNITS=300,CAP_UNITS=9000;
// Legacy lines only so an already-running old APK session can exit a
// position it opened under 35/40/45; new phone never sends that mode.
const GUARD_UNITS=4500,LOWER_UNITS=3500;
const MAX_CONTRACTS=160,MIN_BUDGET_CENTS=42,PERCENTS=[1,2,5,10],DEFAULT_PERCENT=2;
function percentStake(balance,percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<0||!PERCENTS.includes(percent))throw Error("INVALID_RISK_STATE");
 return Math.min(Math.floor(balance/100)*percent+Math.floor((balance%100)*percent/100),
   (CAP_UNITS/100+2)*MAX_CONTRACTS);
}
// Exactly percent of balance, no rounding up, matching the phone. Below
// MIN_BUDGET_CENTS (1 contract) it does not trade; server cap is percent only.
function stake(balance,percent=DEFAULT_PERCENT){
 return percentStake(balance,percent);
}
function valid(q){
 return q&&/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker)&&
 Number.isSafeInteger(q.exchangeIndex)&&q.exchangeIndex>=0&&Number.isSafeInteger(q.observedAt)&&
 Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&
 q.yesBid>=0&&q.yesBid<=q.yesAsk&&q.yesAsk<=10000;
}
const ask=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
// Ordering of signed observations. Live orderbook deltas arrive faster than
// 1/ms in bursts, so consecutive quotes routinely share an observedAt
// millisecond; requiring strict timestamp increase rejected every live buy
// on 2026-12-17 (hit pair and/or cross pair in the same ms, permanently
// poisoning that market's evidence). The signed streamSeq is the real order
// within one stream; across stream rotations timestamps only need to not go
// backwards. Prices in signed quotes still have to show both crosses.
function ordered(hitPrior,hit,prior,entry){
 const qs=[hitPrior,hit,prior,entry];
 if(qs.every(q=>typeof q.streamId==="string"&&q.streamId===qs[0].streamId&&
    Number.isSafeInteger(q.streamSeq)))
  return hitPrior.streamSeq<hit.streamSeq&&hit.streamSeq<=prior.streamSeq&&
   prior.streamSeq<entry.streamSeq;
 return hitPrior.observedAt<=hit.observedAt&&hit.observedAt<=prior.observedAt&&
  prior.observedAt<=entry.observedAt&&hitPrior.observedAt<entry.observedAt;
}
// Server-verifiable evidence: first side crossed down to 20c, then that same
// side crossed up through the 40c buy mark. There is no 45c re-entry:
// after any sell the next buy is again a cross up through 40c.
// Returns {rule} or {reason} so rejections are diagnosable from phone logs.
function evidenceWithReason(hitPrior,hit,prior,entry,{id,mirrored,markUnits,cycle,percent,mode}={}){
 if(id!==RULE_ID)return{reason:"RULE"};
 const reverse=mode==="reverse";
 if(typeof mirrored!=="boolean"||
  (reverse?!Number.isSafeInteger(markUnits)||markUnits<REVERSE_UNITS||markUnits>=CAP_UNITS
          :markUnits!==BUY_UNITS)||
  !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||!PERCENTS.includes(percent))
  return{reason:"PARAMS"};
 if(![hitPrior,hit,prior,entry].every(valid))return{reason:"QUOTE_SHAPE"};
 const side=mirrored?"NO":"YES";
 const same=[hit,prior,entry].every(q=>q.ticker===hitPrior.ticker&&q.closeTime===hitPrior.closeTime&&
   q.exchangeIndex===hitPrior.exchangeIndex);
 if(!same)return{reason:"MARKET_MISMATCH"};
 const close=Date.parse(entry.closeTime);
 // Every observation must lie inside this market's 15m window, not just
 // the entry: a pre-open or post-close hit/prior is not this market's cross.
 if(!Number.isFinite(close)||[hitPrior,hit,prior,entry].some(q=>
   q.observedAt>=close||q.observedAt<close-900000))
  return{reason:"ENTRY_WINDOW"};
 if(!ordered(hitPrior,hit,prior,entry))return{reason:"ORDER"};
 // The hit side crossed down to 20c; the other side did not cross first in
 // these two observations (it cannot also be at/below 20c ask).
 // ask 10000 is the absent-opposite-bid sentinel, not an executable ask:
 // it cannot be the "above 20c" side of a cross down to 20c.
 if(!(ask(hitPrior,side)>HIT_UNITS&&ask(hitPrior,side)<10000&&ask(hit,side)<=HIT_UNITS))
  return{reason:"HIT_CROSS"};
 if(reverse){
  // prior is the low-ask sample since the sell; markUnits=low+3 trigger.
  // Entry may gap past the trigger, but never at/above the 90c cap.
  if(!(ask(prior,side)+REVERSE_UNITS<=markUnits&&ask(entry,side)>=markUnits&&
       ask(entry,side)<CAP_UNITS))
   return{reason:"REVERSE_BUY"};
  return{rule:{id,mirrored,side,mode:"reverse",triggerUnits:markUnits,
   limitUnits:ask(entry,side),markUnits,cycle,percent}};
 }
 if(!(ask(prior,side)<markUnits&&ask(entry,side)>=markUnits&&ask(entry,side)<=markUnits+200))
  return{reason:"BUY_CROSS"};
 return{rule:{id,mirrored,side,mode:"initial",triggerUnits:markUnits,
  limitUnits:markUnits,markUnits,cycle,percent}};
}
function evidence(hitPrior,hit,prior,entry,opts){
 return evidenceWithReason(hitPrior,hit,prior,entry,opts).rule??null;
}
// Buy limit entry+2c capped <90c, floored onto a valid Kalshi tick
// (0.1c in tails, whole cents 10-90c) so sizing/log match the sent order.
function buyLimit(entryUnits){
 const raw=Math.min(entryUnits+200,CAP_UNITS-1);
 return Math.floor(raw/(raw<1000?10:100))*(raw<1000?10:100);
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,RULE_ID,HIT_UNITS,BUY_UNITS,TRAIL_UNITS,REVERSE_UNITS,CAP_UNITS,GUARD_UNITS,LOWER_UNITS,MAX_CONTRACTS,
 MIN_BUDGET_CENTS,PERCENTS,DEFAULT_PERCENT,stake,percentStake,buyLimit,evidence,evidenceWithReason,enabled,valid,ask};
