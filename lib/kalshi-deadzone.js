"use strict";
// Andrew's filtered leave-10 method (approved 2026-12-30),
// replacing build 1065 leave-10 hold. BTC 15m only.
// Units 1/10000 dollar.
// 1. First side whose ask hits <=10c (cross from >10c) locks.
// 2. Buy ONCE at the FIRST leave back up through 10c with <=150s
//    left, only if every BTC filter passes at that crossing
//    (lib/kalshi-btc.js): all 24 hours, BTC within $34 of
//    target, BTC not falling prior 60s (oriented), prior 5-min
//    BTC range < $190. Filter fail = no buy this market.
//    Taker IOC limit 99c fills at the current ask; never post-only.
// 3. Sell the whole position at bid <=7c ONLY if BTC EMA10
//    (oriented) is falling over 15s; otherwise hold to settlement.
//    No other sells/stops/repeats.
// 4. Sizing: custom balance = test, Andrew picks % (max 50%).
//    Full = automatic, no choice: balance < $3,000 -> 50%;
//    balance >= $3,000 -> stake ~$200/buy. Stake cap $304/buy;
//    contracts=floor(stake/ask), never rounded up.
// 5. Daily profit cutoff $2,000 net/day, EXCEPT the first trading
//    day (unlimited). Old +25%/-10% cutoffs are gone.
// File/module name kept for import stability; strategy is leave-10.
// VERSION is the strategy gate (capabilities + strategyVersion on
// every arm/buy); RULE_ID stays 95 so ledger rows from the previous
// build reconcile under the same rule (matches phone).
const VERSION="btc-leave10-filtered-sell7ema-24h-v22",RULE_ID=95;
const HIT_UNITS=1000,BUY_UNITS=9900,WINDOW_MS=150000;
const MAX_CONTRACTS=10000,MIN_BUDGET_CENTS=11,STAKE_CAP_CENTS=30400,
  PERCENTS=[1,2,5,10,15,20,30,40,50],DEFAULT_PERCENT=5,
  MAX_PERCENT=50,AUTO_SWITCH_CENTS=300000,AUTO_STAKE_CENTS=20000,
  DAILY_PROFIT_CAP_CENTS=200000,SELL_UNITS=700;
const SELL_REASON="SELL7_EMA10_FALLING";
// Percent on the wire is the EFFECTIVE percent of balance (full
// automatic can be fractional, e.g. $200/$3,000 = 6.67%). Hard max
// 50% ever, custom or full.
const validPercent=p=>typeof p==="number"&&Number.isFinite(p)&&p>0&&p<=MAX_PERCENT;
const validMode=m=>m==="full"||m==="custom";
// Compatibility exports for phone frames that still carry the old
// fields. There are no lines in leave-10; the window opens at
// second 750 (150s left). The API ignores a sent
// linesChecksum (VERSION is the gate); these exist only so old field
// reads return a defined value instead of undefined.
const LINES_CHECKSUM="leave10-filtered-24h-v22",CROSS_SECOND=750;
function percentStake(balance,percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<0||!validPercent(percent))throw Error("INVALID_RISK_STATE");
 // Percent of balance floored, capped at $304, never rounded up.
 return Math.min(Math.floor(balance*percent/100),STAKE_CAP_CENTS);
}
// Andrew sizing: full automatic (no choice) vs custom test (chosen %).
function stakeFor(balance,mode="full",percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<0||!validMode(mode))throw Error("INVALID_RISK_STATE");
 if(mode==="custom")return percentStake(balance,percent);
 if(balance<AUTO_SWITCH_CENTS)return Math.min(Math.floor(balance/2),STAKE_CAP_CENTS);
 return Math.min(AUTO_STAKE_CENTS,STAKE_CAP_CENTS);
}
function effectivePercent(balance,mode="full",percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<=0)return 0;
 return Math.min(MAX_PERCENT,stakeFor(balance,mode,percent)*100/balance);
}
function stake(balance,percent=DEFAULT_PERCENT){return percentStake(balance,percent);}
// $2,000/day net profit cutoff, first trading day exempt.
function dailyCutoffHit(dailyNetCents,firstDay){
 return firstDay!==true&&Number.isSafeInteger(dailyNetCents)&&
   dailyNetCents>=DAILY_PROFIT_CAP_CENTS;
}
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
   !Number.isSafeInteger(cycle)||cycle<1||cycle>1000||!validPercent(percent))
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
 MAX_PERCENT,AUTO_SWITCH_CENTS,AUTO_STAKE_CENTS,DAILY_PROFIT_CAP_CENTS,
 SELL_UNITS,validPercent,validMode,stakeFor,effectivePercent,dailyCutoffHit,
 SELL_REASON,LINES_CHECKSUM,CROSS_SECOND,windowStartMs,inWindow,
 secondIntoMarket,stake,percentStake,contractsFor,buyLimit,sizingUnits,
 evidence,evidenceWithReason,classificationObject,parseClassification,
 enabled,valid,ask};
