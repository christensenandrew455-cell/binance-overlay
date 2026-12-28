"use strict";
// Andrew's maker-30 method (approved 2026-12-27), replacing slow-bulk
// entirely. BTC 15m only. Units 1/10000 dollar.
// 1. First side whose ask hits <=10c (cross from >10c) locks the side.
// 2. If the locked side's ask is >=30c at any time BEFORE 5 min left
//    (observedAt < close-300000), the market is ineligible: never buy.
// 3. In the window (close-300000 <= t < close), if locked, not crossed
//    30 before the window, and ask <30c, fire ONCE to place a resting
//    maker buy at exactly 30c. If ask >=30c at the first window
//    observation, no buy (cannot place the maker order; missed).
// 4. No floor, no speed filter, no stop, no sells, no repeats.
//    Hold to settlement.
// File/module name kept for import stability; strategy is maker-30.
// VERSION is the strategy gate (capabilities + strategyVersion on
// every arm/buy); RULE_ID stays 95 so ledger rows from the previous
// build reconcile under the same rule (matches phone).
const VERSION="btc-maker30-hit10-5min-v16",RULE_ID=95;
const HIT_UNITS=1000,BUY_UNITS=3000,WINDOW_MS=300000;
const MAX_CONTRACTS=833,MIN_BUDGET_CENTS=30,STAKE_CAP_CENTS=25000,
  PERCENTS=[1,2,5,10],DEFAULT_PERCENT=5;
// No sells in maker-30; kept so stale comparisons never match a live
// sell reason and auto-repeat paths stay inert.
const SELL_REASON="MAKER30_NO_SELL";
// Compatibility exports for phone frames that still carry the old
// fields. There are no lines and no 796 cutoff in maker-30; the
// window opens at second 600 (5 min left). The API ignores a sent
// linesChecksum (VERSION is the gate); these exist only so old field
// reads return a defined value instead of undefined.
const LINES_CHECKSUM="maker30-no-lines-v16",CROSS_SECOND=600;
function percentStake(balance,percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<0||!PERCENTS.includes(percent))throw Error("INVALID_RISK_STATE");
 // Exactly percent of balance, never rounded up, capped at $250.
 return Math.min(Math.floor(balance/100)*percent+Math.floor((balance%100)*percent/100),
   STAKE_CAP_CENTS);
}
function stake(balance,percent=DEFAULT_PERCENT){return percentStake(balance,percent);}
// Contracts from a wager at exactly 30c each, never rounded up,
// capped at 833 (833*30c = 24990c <= stake cap). A wager under 30c
// buys zero contracts and must not trade.
function contractsFor(wagerCents){
 if(!Number.isSafeInteger(wagerCents)||wagerCents<0||wagerCents>STAKE_CAP_CENTS)
  throw Error("INVALID_WAGER");
 return Math.min(MAX_CONTRACTS,Math.floor(wagerCents/30));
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
// hit10 cross (ask >10c -> <=10c), entry inside the 5-0 min window
// with ask <30c, markUnits exactly 3000. The prior quote must also
// show ask <30c: a prior at/above 30c means 30c was already reached
// (before the window = ineligible; inside the window = the maker
// placement was already missed). A phone-reported crossed30Before
// flag or eligible=false classification also rejects. Four quotes
// cannot prove the ask never touched 30c between samples; that path
// check is the phone/arm state machine's, same as before.
// Returns {rule} or {reason}. Signature kept from slow-bulk; the old
// lastLe30AtMs/cross40AtMs/dt30Ms opts are ignored.
function evidenceWithReason(hitPrior,hit,prior,entry,
  {id,mirrored,markUnits,cycle,percent,mode,crossed30Before,eligible}={}){
 if(id!==RULE_ID)return{reason:"RULE"};
 if(typeof mirrored!=="boolean"||!["initial",undefined].includes(mode)||
  !Number.isSafeInteger(markUnits)||
  !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||!PERCENTS.includes(percent))
  return{reason:"PARAMS"};
 if(markUnits!==BUY_UNITS)return{reason:"MARK"};
 if(crossed30Before===true||eligible===false)return{reason:"CROSSED30_BEFORE_WINDOW"};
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
 const entryAsk=ask(entry,side);
 if(!(entryAsk>=1&&entryAsk<BUY_UNITS))return{reason:"ENTRY_ASK"};
 if(!(ask(prior,side)>=1&&ask(prior,side)<BUY_UNITS))return{reason:"CROSSED30"};
 return{rule:{id,mirrored,side,mode:"initial",triggerUnits:BUY_UNITS,
  limitUnits:BUY_UNITS,markUnits:BUY_UNITS,cycle,percent,resting:true,
  hitAtMs:hit.observedAt,windowAtMs:entry.observedAt,
  // Compatibility aliases for phone frames: hit40AtMs carries the
  // window/order time, dt30Ms/lastLe30AtMs have no maker-30 meaning.
  cross40AtMs:entry.observedAt,lastLe30AtMs:null,dt30Ms:null,eligible:true}};
}
function evidence(hitPrior,hit,prior,entry,opts){
 return evidenceWithReason(hitPrior,hit,prior,entry,opts).rule??null;
}
// Resting maker buy is exactly 30c; sizing is wager/30c, no cushion.
function buyLimit(){return BUY_UNITS;}
function sizingUnits(){return BUY_UNITS;}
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
  ineligibleReason:eligible===true?null:(idleReason?String(idleReason).replace(/^(?:MAKER30|SLOWBULK)_INELIGIBLE_/,""):null),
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
