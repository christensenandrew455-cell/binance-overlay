"use strict";
// Andrew's chop trail5 peak-2 system (approved 2026-12-19, replaces
// reverse buyback; exact $756 exact / $600 live-cost model): first side
// to hit 20c locks; first buy cross up 40c. Normal exits are the
// 35/40/45 dead zone (guard 45 passed -> sell bid<=40; no guard ->
// sell bid<=35). CHOP = >=3 crossings of 40c (strict >40 state) in the
// first 3 minutes after the first buy, latched for the market. In chop,
// holding also sells when bid <= peak-so-far-5c (peak>=45 only); after
// EVERY sell (trail or stop, Andrew 2026-12-21), buy back crossing up
// through old peak (trail12, Andrew 2026-12-21; level <90c, no cancel
// below 40c, no reset to cross-40; stop at peak 41 arms buyback 41). Repeat; hold
// to settlement if no sell.
// Units are 1/10000 dollar. BTC 15m only.
const VERSION="btc-buy40-stop30-asktrail12-peak-noreset-v12",RULE_ID=95;
const HIT_UNITS=2000,BUY_UNITS=4000,TRAIL_UNITS=1200,BUYBACK_UNITS=0,CAP_UNITS=9000;
const GUARD_UNITS=4800,LOWER_UNITS=3000,REBUY_STEP_UNITS=0,REBUY_CAP_UNITS=4000,BOUNCE_PEAK_UNITS=4800,
 REBUY_LEVELS=[4000],CHOP_WINDOW_MS=180000,CHOP_CROSSINGS=3,STOP_OFFSET_UNITS=1000,TRAIL_ARM_OFFSET_UNITS=800;
const MAX_CONTRACTS=160,MAX_BUYS_PER_MARKET=1000,MIN_BUDGET_CENTS=42,PERCENTS=[1,2,5,10],DEFAULT_PERCENT=2;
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
// Climbing rebuy (Andrew approved 2026-12-20): bounce = sold cycle
// peaking <48c; normal rebuy level = 40+2*bounces capped 48c, reset
// on a cycle peaking >=48c; trail buyback = max(peak-2, escalated).
function rebuyUnits(bounces){return BUY_UNITS;}
const validRebuy=u=>REBUY_LEVELS.includes(u);
// Server-verifiable evidence: first side crossed down to 20c, then that same
// side crossed up through the buy mark (40c first buy, climbing rebuy
// 42/44/46/48c after bounces).
// Returns {rule} or {reason} so rejections are diagnosable from phone logs.
function evidenceWithReason(hitPrior,hit,prior,entry,{id,mirrored,markUnits,cycle,percent,mode}={}){
 if(id!==RULE_ID)return{reason:"RULE"};
 const buyback=mode==="buyback";
 if(typeof mirrored!=="boolean"||
  (buyback?!Number.isSafeInteger(markUnits)||markUnits<=0||markUnits>=CAP_UNITS
          :!validRebuy(markUnits))||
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
 if(buyback){
  // markUnits = old peak. Cross up through it, entry within the
  // same +2c cushion as a 40c cross; level itself is <90c (model cap).
  if(!(ask(prior,side)<markUnits&&ask(entry,side)>=markUnits&&
       ask(entry,side)<=markUnits+200))
   return{reason:"BUYBACK_CROSS"};
  return{rule:{id,mirrored,side,mode:"buyback",triggerUnits:markUnits,
   limitUnits:markUnits,markUnits,cycle,percent}};
 }
 if(!(ask(prior,side)<markUnits&&ask(entry,side)>=markUnits&&ask(entry,side)<=markUnits+200))
  return{reason:"BUY_CROSS"};
 return{rule:{id,mirrored,side,mode:"initial",triggerUnits:markUnits,
  limitUnits:markUnits,markUnits,cycle,percent}};
}
function evidence(hitPrior,hit,prior,entry,opts){
 return evidenceWithReason(hitPrior,hit,prior,entry,opts).rule??null;
}
// Buy limit entry+2c, floored onto a valid Kalshi tick (0.1c in tails
// below 10c / above 90c, whole cents 10-90c) so sizing/log match the
// sent order. Buyback levels are <90c so limits stay <=92c.
function buyLimit(entryUnits){
 const raw=Math.min(entryUnits+200,9990);
 const tick=(raw<1000||raw>9000)?10:100;
 return Math.floor(raw/tick)*tick;
}
// Chop state seeded phone->server each arm and returned in sell
// frames, so crossings counted on either side survive rotations.
// firstBuyAtMs 0 = no buy yet; above40 null = state not yet seeded.
function validChop(c,closeMs){
 if(c==null)return{firstBuyAtMs:0,crossings:0,above40:null,chopActive:false};
 if(typeof c!=="object"||!Number.isSafeInteger(c.firstBuyAtMs)||
    !Number.isSafeInteger(c.crossings)||c.crossings<0||c.crossings>999||
    !(c.above40===null||typeof c.above40==="boolean")||
    typeof c.chopActive!=="boolean")return null;
 if(c.firstBuyAtMs!==0&&(!Number.isFinite(closeMs)||
    c.firstBuyAtMs<closeMs-900000||c.firstBuyAtMs>=closeMs))return null;
 if(c.chopActive&&c.crossings<CHOP_CROSSINGS)return null;
 return{firstBuyAtMs:c.firstBuyAtMs,crossings:c.crossings,
  above40:c.above40,chopActive:c.chopActive};
}
// Count one ask observation toward chop (first 3m after first buy,
// strict >40 state transitions, latched). Mutates and returns state.
function observeChop(c,askUnits,atMs){
 return c; // chop removed 2026-12-21
 if(!c||!c.firstBuyAtMs||atMs-c.firstBuyAtMs>CHOP_WINDOW_MS||
    askUnits<=0||askUnits>=10000)return c;
 const above=askUnits>BUY_UNITS;
 if(c.above40!==null&&above!==c.above40)c.crossings++;
 c.above40=above;
 if(c.crossings>=CHOP_CROSSINGS)c.chopActive=true;
 return c;
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,MAX_BUYS_PER_MARKET,STOP_OFFSET_UNITS,TRAIL_ARM_OFFSET_UNITS,RULE_ID,HIT_UNITS,BUY_UNITS,REBUY_STEP_UNITS,REBUY_CAP_UNITS,BOUNCE_PEAK_UNITS,REBUY_LEVELS,rebuyUnits,validRebuy,TRAIL_UNITS,BUYBACK_UNITS,CAP_UNITS,GUARD_UNITS,LOWER_UNITS,CHOP_WINDOW_MS,CHOP_CROSSINGS,MAX_CONTRACTS,
 MIN_BUDGET_CENTS,PERCENTS,DEFAULT_PERCENT,stake,percentStake,buyLimit,validChop,observeChop,evidence,evidenceWithReason,enabled,valid,ask};
