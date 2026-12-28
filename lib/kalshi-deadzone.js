"use strict";
// Andrew's leave-10 method (approved 2026-12-28), replacing maker-30
// entirely. BTC 15m only. Units 1/10000 dollar.
// 1. First side whose ask hits <=10c (cross from >10c) locks the side.
// 2. Buy ONCE when that side first leaves back up through 10c
//    (prev ask <=10c, now >10c) with <=150 seconds left. A leave
//    crossing earlier than that does not buy; a later leave crossing
//    inside the window still can (first leave inside window buys).
// 3. No max buy price: taker IOC limit 99c fills at the current ask
//    whatever it lands at (model average buy 14.3c). Never post-only
//    (post-only above ask rejects; build 1063 lesson).
// 4. No stop, no trailing stop, no sells, no repeats. Hold to
//    settlement. Stake capped $304/buy (~$2,000/day expected);
//    contracts=floor(stake/ask), never rounded up.
// File/module name kept for import stability; strategy is leave-10.
// VERSION is the strategy gate (capabilities + strategyVersion on
// every arm/buy); RULE_ID stays 95 so ledger rows from the previous
// build reconcile under the same rule (matches phone).
const VERSION="btc-leave10-hit10-150s-hold-v17",RULE_ID=95;
const HIT_UNITS=1000,BUY_UNITS=9900,WINDOW_MS=150000;
const MAX_CONTRACTS=10000,MIN_BUDGET_CENTS=11,STAKE_CAP_CENTS=30400,
  PERCENTS=[1,2,5,10],DEFAULT_PERCENT=5;
// No sells in leave-10; kept so stale comparisons never match a live
// sell reason and auto-repeat paths stay inert.
const SELL_REASON="LEAVE10_NO_SELL";
// Compatibility exports for phone frames that still carry the old
// fields. There are no lines in leave-10; the window opens at
// second 750 (150s left). The API ignores a sent
// linesChecksum (VERSION is the gate); these exist only so old field
// reads return a defined value instead of undefined.
const LINES_CHECKSUM="leave10-no-lines-v17",CROSS_SECOND=750;
function percentStake(balance,percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<0||!PERCENTS.includes(percent))throw Error("INVALID_RISK_STATE");
 // Exactly percent of balance, never rounded up, capped at $304.
 return Math.min(Math.floor(balance/100)*percent+Math.floor((balance%100)*percent/100),
   STAKE_CAP_CENTS);
}
function stake(balance,percent=DEFAULT_PERCENT){return percentStake(balance,percent);}
// Contracts from a wager at the entry ask, never rounded up:
// floor(stake/ask). Stake too small for 1 contract = 0, no trade.
function contractsFor(wagerCents,askUnits){
 if(!Number.isSafeInteger(wagerCents)||wagerCents<0||wagerCents>STAKE_CAP_CENTS)
  throw Error("INVALID_WAGER");
 if(!Number.isSafeInteger(askUnits)||askUnits<1||askUnits>9900)
  throw Error("INVALID_ASK");
 return Math.min(MAX_CONTRACTS,Math.floor(wagerCents*100/askUnits));
}
function valid(q){
 return q&&/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker)&&
 Number.isSafeInteger(q.exchangeIndex)&&q.exchangeIndex>=0&&Number.isSafeInteger(q.observedAt)&&
 Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&
 q.yesBid>=0&&q.yesBid<=q.yesAsk&&q.yesAsk<=10000;
}
const ask=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
const windowStartMs=closeMs=>closeMs-WINDOW_MS;
const inWindow=(closeMs,atMs)=>Number.isFinite(closeMs)&&Number.isSafeInteger(atMs)&&
  atMs>=closeMs-WINDOW_MS&&atMs<closeMs;
// Second into the 15m market for an observation, or null outside it.
function secondIntoMarket(closeMs,atMs){
 if(!Number.isFinite(closeMs)||!Number.isSafeInteger(atMs))return null;
 const sec=Math.floor((atMs-(closeMs-900000))/1000);
 return sec>=0&&sec<900?sec:null;
}
// Ordering of signed observations (same-ms stream deltas are routine;
// streamSeq is the real order within one stream).
function ordered(hitPrior,hit,prior,entry){
 const qs=[hitPrior,hit,prior,entry];
 if(qs.every(q=>typeof q.streamId==="string"&&q.streamId===qs[0].streamId&&
    Number.isSafeInteger(q.streamSeq)))
  return hitPrior.streamSeq<hit.streamSeq&&hit.streamSeq<=prior.streamSeq&&
   prior.streamSeq<entry.streamSeq;
 return hitPrior.observedAt<=hit.observedAt&&hit.observedAt<=prior.observedAt&&
  prior.observedAt<=entry.observedAt&&hitPrior.observedAt<entry.observedAt;
}
// Server-verifiable evidence for the phone REST buy fallback:
// hit10 cross (ask >10c -> <=10c), prior ask <=10c, entry ask >10c
// (the leave crossing) with <=150s left, markUnits = entry ask.
// Returns {rule} or {reason}. Signature kept from slow-bulk; the old
// crossed30Before/eligible opts are ignored (no ineligibility rule).
function evidenceWithReason(hitPrior,hit,prior,entry,
  {id,mirrored,markUnits,cycle,percent,mode}={}){
 if(id!==RULE_ID)return{reason:"RULE"};
 if(typeof mirrored!=="boolean"||!["initial",undefined].includes(mode)||
  !Number.isSafeInteger(markUnits)||
  !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||!PERCENTS.includes(percent))
  return{reason:"PARAMS"};
 if(![hitPrior,hit,prior,entry].every(valid))return{reason:"QUOTE_SHAPE"};
 const side=mirrored?"NO":"YES";
 const same=[hit,prior,entry].every(q=>q.ticker===hitPrior.ticker&&q.closeTime===hitPrior.closeTime&&
   q.exchangeIndex===hitPrior.exchangeIndex);
 if(!same)return{reason:"MARKET_MISMATCH"};
 const close=Date.parse(entry.closeTime);
 if(!Number.isFinite(close)||[hitPrior,hit,prior,entry].some(q=>
   q.observedAt>=close||q.observedAt<close-900000))
  return{reason:"ENTRY_WINDOW"};
 if(!ordered(hitPrior,hit,prior,entry))return{reason:"ORDER"};
 // ask 10000 is the absent-opposite-bid sentinel, not executable.
 if(!(ask(hitPrior,side)>HIT_UNITS&&ask(hitPrior,side)<10000&&ask(hit,side)<=HIT_UNITS))
  return{reason:"HIT_CROSS"};
 if(!inWindow(close,entry.observedAt))return{reason:"NOT_IN_WINDOW"};
 const entryAsk=ask(entry,side),priorAsk=ask(prior,side);
 if(!(priorAsk>=1&&priorAsk<=HIT_UNITS))return{reason:"PRIOR_NOT_LE_10"};
 if(!(entryAsk>HIT_UNITS&&entryAsk<10000))return{reason:"ENTRY_NOT_LEAVE"};
 if(markUnits!==entryAsk)return{reason:"MARK"};
 return{rule:{id,mirrored,side,mode:"initial",triggerUnits:entryAsk,
  limitUnits:BUY_UNITS,markUnits:entryAsk,cycle,percent,resting:false,
  hitAtMs:hit.observedAt,windowAtMs:entry.observedAt,
  cross40AtMs:entry.observedAt,lastLe30AtMs:null,dt30Ms:null,eligible:true}};
}
function evidence(hitPrior,hit,prior,entry,opts){
 return evidenceWithReason(hitPrior,hit,prior,entry,opts).rule??null;
}
// Taker IOC limit is 99c (fills at ask); sizing uses the entry ask.
function buyLimit(){return BUY_UNITS;}
function sizingUnits(askUnits){return askUnits;}
// Phone classification object shape (kept from slow-bulk so frames
// don't break): {classified,eligible,ineligibleReason,side,dt30Ms,
// hit20AtMs,hit40AtMs}. Maker-30 semantics: hit20AtMs = hit10 lock
// time, hit40AtMs = window/order time, dt30Ms always null,
// classified = eligibility decided (crossed 30 before the window,
// missed window, or order placed), eligible = order placed/placing.
function classificationObject({side,hitAtMs,windowAtMs,cross40AtMs,crossed30Before,eligible,idleReason}={}){
 const orderAtMs=windowAtMs??cross40AtMs??null;
 const classified=eligible!=null||crossed30Before===true||orderAtMs!=null;
 return{classified,eligible:eligible===true,
  ineligibleReason:eligible===true?null:(idleReason?String(idleReason).replace(/^(?:LEAVE10|MAKER30|SLOWBULK)_INELIGIBLE_/,""):null),
  side:side??null,dt30Ms:null,
  hit20AtMs:hitAtMs??0,hit40AtMs:orderAtMs??0};
}
function parseClassification(c){
 if(!c||typeof c!=="object")return{};
 const hit40AtMs=Number.isSafeInteger(c.hit40AtMs)&&c.hit40AtMs>0?c.hit40AtMs:null;
 const classified=c.classified===true;
 return{side:["YES","NO"].includes(c.side)?c.side:undefined,
  hitAtMs:Number.isSafeInteger(c.hit20AtMs)&&c.hit20AtMs>0?c.hit20AtMs:undefined,
  windowAtMs:classified&&c.eligible===true?hit40AtMs:undefined,
  cross40AtMs:classified&&c.eligible===true?hit40AtMs:undefined,
  crossed30Before:classified&&c.eligible!==true?true:undefined,
  eligible:classified?c.eligible===true:undefined};
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,RULE_ID,HIT_UNITS,BUY_UNITS,WINDOW_MS,
 MAX_CONTRACTS,MIN_BUDGET_CENTS,STAKE_CAP_CENTS,PERCENTS,DEFAULT_PERCENT,
 SELL_REASON,LINES_CHECKSUM,CROSS_SECOND,windowStartMs,inWindow,
 secondIntoMarket,stake,percentStake,contractsFor,buyLimit,sizingUnits,
 evidence,evidenceWithReason,classificationObject,parseClassification,
 enabled,valid,ask};
