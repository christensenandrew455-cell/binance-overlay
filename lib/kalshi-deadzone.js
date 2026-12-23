"use strict";
// Andrew's slow-bulk repeat strategy (approved 2026-12-22), replacing
// buy40/stop/trail/buyback entirely. BTC 15m only. Units 1/10000 dollar.
// 1. First side to hit 20c locks the side. No buy before hit20.
// 2. dt30 = cross40 time - last time locked-side ask was <=30c before
//    that cross. dt30<=5s is FAST (exactly 5s fast): never buy.
//    dt30>5s is slow. Falling back to <=30c resets the last-<=30 time.
// 3. Rare minutes: hit40 with minutes-left in [14,15),[13,14),[0,1)
//    never buys. Eligible only 1<=minutesLeft<13 at cross40.
// 4. Eligible: buy crossing UP through the blue buy line for that
//    second (purple line from second 796, cap 90c), NO buy limit
//    (order 99c, fills wherever ask is). Already above the line at
//    classification: buy immediately. Repeat unlimited after sells.
// 5. Sell whole position when ask < red sell line for that second
//    (purple after cross), floor = trigger line-3c held on retries.
// File/module name kept for import stability; strategy is slow-bulk.
const {CROSS_SECOND,BUY_LINE_UNITS,SELL_LINE_UNITS,LINES_CHECKSUM}=
  require("./kalshi-slowbulk-lines");
// VERSION is the strategy gate (capabilities + strategyVersion on
// every arm/buy); RULE_ID stays 95 so ledger rows from the previous
// build reconcile under the same rule (matches phone).
const VERSION="btc-slowbulk-lines-repeat-nolimit-v14",RULE_ID=95;
const HIT_UNITS=2000,DT30_LEVEL_UNITS=3000,CROSS40_UNITS=4000,
  FAST_MAX_DT30_MS=5000,CAP_UNITS=9000,NO_LIMIT_UNITS=9900;
// MIN_BUDGET: lowest buy line 22.35 + 2 ref, ceil = 25c.
const MAX_CONTRACTS=160,MIN_BUDGET_CENTS=25,PERCENTS=[1,2,5,10],DEFAULT_PERCENT=2;
const SELL_REASON="SLOWBULK_LINE_SELL";
function percentStake(balance,percent=DEFAULT_PERCENT){
 if(!Number.isSafeInteger(balance)||balance<0||!PERCENTS.includes(percent))throw Error("INVALID_RISK_STATE");
 return Math.min(Math.floor(balance/100)*percent+Math.floor((balance%100)*percent/100),
   (CAP_UNITS/100+2)*MAX_CONTRACTS);
}
// Exactly percent of balance, never rounded up, matching the phone.
function stake(balance,percent=DEFAULT_PERCENT){return percentStake(balance,percent);}
function valid(q){
 return q&&/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker)&&
 Number.isSafeInteger(q.exchangeIndex)&&q.exchangeIndex>=0&&Number.isSafeInteger(q.observedAt)&&
 Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&
 q.yesBid>=0&&q.yesBid<=q.yesAsk&&q.yesAsk<=10000;
}
const ask=(q,side)=>side==="YES"?q.yesAsk:10000-q.yesBid;
// Second into the 15m market for an observation, or null outside it.
function secondIntoMarket(closeMs,atMs){
 if(!Number.isFinite(closeMs)||!Number.isSafeInteger(atMs))return null;
 const sec=Math.floor((atMs-(closeMs-900000))/1000);
 return sec>=0&&sec<900?sec:null;
}
function buyLineUnits(second){
 return Number.isSafeInteger(second)&&second>=0&&second<900?BUY_LINE_UNITS[second]:null;
}
function sellLineUnits(second){
 return Number.isSafeInteger(second)&&second>=0&&second<900?SELL_LINE_UNITS[second]:null;
}
const buyLineAt=(closeMs,atMs)=>buyLineUnits(secondIntoMarket(closeMs,atMs));
const sellLineAt=(closeMs,atMs)=>sellLineUnits(secondIntoMarket(closeMs,atMs));
// Classification at the first cross up through 40c. lastLe30AtMs must
// be known: unknown timing stands down (never guess slow).
function classify({closeMs,cross40AtMs,lastLe30AtMs}={}){
 if(!Number.isFinite(closeMs)||!Number.isSafeInteger(cross40AtMs)||
    cross40AtMs<closeMs-900000||cross40AtMs>=closeMs)
  return{eligible:false,reason:"WINDOW",dt30Ms:null,minutesLeft:null};
 const minutesLeft=(closeMs-cross40AtMs)/60000;
 if(!Number.isSafeInteger(lastLe30AtMs)||lastLe30AtMs>=cross40AtMs||
    lastLe30AtMs<closeMs-900000)
  return{eligible:false,reason:"DT30_UNKNOWN",dt30Ms:null,minutesLeft};
 const dt30Ms=cross40AtMs-lastLe30AtMs;
 if(dt30Ms<=FAST_MAX_DT30_MS)return{eligible:false,reason:"FAST",dt30Ms,minutesLeft};
 if(!(minutesLeft>=1&&minutesLeft<13))
  return{eligible:false,reason:"RARE_MINUTE",dt30Ms,minutesLeft};
 return{eligible:true,reason:"ELIGIBLE",dt30Ms,minutesLeft};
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
// Server-verifiable evidence for the phone REST buy fallback: hit20
// cross, eligible slow-bulk classification (recomputed server-side
// from cross40/last-<=30 times), and a cross UP through the blue/
// purple buy line at the entry second (markUnits must equal that
// line), or entry exactly at classification already above the line.
// NO buy limit. Returns {rule} or {reason}.
function evidenceWithReason(hitPrior,hit,prior,entry,
  {id,mirrored,markUnits,cycle,percent,mode,lastLe30AtMs,cross40AtMs,dt30Ms,hit40AtMs}={}){
 if(cross40AtMs==null&&Number.isSafeInteger(hit40AtMs))cross40AtMs=hit40AtMs;
 if(lastLe30AtMs==null&&Number.isSafeInteger(cross40AtMs)&&Number.isSafeInteger(dt30Ms))lastLe30AtMs=cross40AtMs-dt30Ms;
 if(id!==RULE_ID)return{reason:"RULE"};
 if(typeof mirrored!=="boolean"||!["initial","repeat",undefined].includes(mode)||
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
 const cls=classify({closeMs:close,cross40AtMs,lastLe30AtMs});
 if(!cls.eligible)return{reason:"INELIGIBLE_"+cls.reason};
 if(cross40AtMs<hit.observedAt||entry.observedAt<cross40AtMs)
  return{reason:"CLASSIFICATION_ORDER"};
 const line=buyLineAt(close,entry.observedAt);
 if(line===null||markUnits!==line)return{reason:"BUY_LINE"};
 const crossed=ask(prior,side)<line&&ask(entry,side)>=line&&ask(entry,side)<10000;
 const immediate=entry.observedAt===cross40AtMs&&ask(entry,side)>=line&&ask(entry,side)<10000;
 if(!crossed&&!immediate)return{reason:"BUY_CROSS"};
 return{rule:{id,mirrored,side,mode:mode||"initial",triggerUnits:line,
  limitUnits:NO_LIMIT_UNITS,markUnits:line,cycle,percent,
  hitAtMs:hit.observedAt,lastLe30AtMs,cross40AtMs,dt30Ms:cls.dt30Ms,eligible:true}};
}
function evidence(hitPrior,hit,prior,entry,opts){
 return evidenceWithReason(hitPrior,hit,prior,entry,opts).rule??null;
}
// NO buy limit: order price 99c. Sizing reference is buy-line+2c, so
// contract count is figured from the line, never rounded up; a high
// fill can spend above the nominal stake (told to Andrew).
function buyLimit(){return NO_LIMIT_UNITS;}
function sizingUnits(triggerUnits){return triggerUnits+200;}
// Phone classification object shape:
// {classified,eligible,ineligibleReason,side,dt30Ms,hit20AtMs,hit40AtMs}
function classificationObject({side,hitAtMs,lastLe30AtMs,cross40AtMs,dt30Ms,eligible,idleReason}={}){
 const classified=cross40AtMs!=null||eligible!=null;
 return{classified,eligible:eligible===true,
  ineligibleReason:eligible===true?null:(idleReason?String(idleReason).replace(/^SLOWBULK_INELIGIBLE_/,""):null),
  side:side??null,dt30Ms:dt30Ms??(cross40AtMs!=null&&lastLe30AtMs!=null?cross40AtMs-lastLe30AtMs:null),
  hit20AtMs:hitAtMs??0,hit40AtMs:cross40AtMs??0};
}
function parseClassification(c){
 if(!c||typeof c!=="object")return{};
 const hit40AtMs=Number.isSafeInteger(c.hit40AtMs)&&c.hit40AtMs>0?c.hit40AtMs:null;
 const dt30Ms=Number.isSafeInteger(c.dt30Ms)?c.dt30Ms:null;
 return{side:["YES","NO"].includes(c.side)?c.side:undefined,
  hitAtMs:Number.isSafeInteger(c.hit20AtMs)&&c.hit20AtMs>0?c.hit20AtMs:undefined,
  cross40AtMs:c.classified===true?hit40AtMs:undefined,
  lastLe30AtMs:c.classified===true&&hit40AtMs!==null&&dt30Ms!==null?hit40AtMs-dt30Ms:undefined,
  eligible:c.classified===true?c.eligible===true:undefined};
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,RULE_ID,HIT_UNITS,DT30_LEVEL_UNITS,CROSS40_UNITS,
 FAST_MAX_DT30_MS,CAP_UNITS,NO_LIMIT_UNITS,MAX_CONTRACTS,MIN_BUDGET_CENTS,
 PERCENTS,DEFAULT_PERCENT,SELL_REASON,CROSS_SECOND,LINES_CHECKSUM,
 BUY_LINE_UNITS,SELL_LINE_UNITS,secondIntoMarket,buyLineUnits,sellLineUnits,
 buyLineAt,sellLineAt,classify,stake,percentStake,buyLimit,sizingUnits,
 evidence,evidenceWithReason,classificationObject,parseClassification,enabled,valid,ask};
