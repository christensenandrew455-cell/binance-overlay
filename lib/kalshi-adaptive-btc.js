"use strict";
// Exact counterpart to Android rule 94. Units are 1/10000 dollar.
const VERSION="btc-85-settlement-7pct-et-cutoffs-v2",RULE_ID=94;
const LOOKBACK_MS=240000,HISTORY_WINDOW_MS=360000,ENTRY_UNITS=8500,MAX_CONTRACTS=100,ALLOCATION_PERCENT=7;
// Whole cents, bounded by the existing live 100-contract safety cap.
function stake(balance){
 if(!Number.isSafeInteger(balance)||balance<0)throw Error("INVALID_RISK_STATE");
 return Math.min(Math.floor(balance/100)*ALLOCATION_PERCENT+Math.floor((balance%100)*ALLOCATION_PERCENT/100),87*MAX_CONTRACTS);
}
function valid(q){
 return q&&/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker)&&
 Number.isSafeInteger(q.exchangeIndex)&&q.exchangeIndex>=0&&Number.isSafeInteger(q.observedAt)&&
 Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&
 q.yesBid>=0&&q.yesBid<=q.yesAsk&&q.yesAsk<=10000;
}
function evidence(prior,q,id,mirrored){
 if(id!==RULE_ID||typeof mirrored!=="boolean"||!valid(q)||!valid(prior)||
 prior.ticker!==q.ticker||prior.closeTime!==q.closeTime||prior.exchangeIndex!==q.exchangeIndex)return null;
 const left=Date.parse(q.closeTime)-q.observedAt;
 if(!Number.isFinite(left)||left<=0||left>LOOKBACK_MS)return null;
 const yes=q.yesAsk===ENTRY_UNITS,no=10000-q.yesBid===ENTRY_UNITS;
 if(yes===no||mirrored!==no)return null;
 return {id,mirrored,side:no?"NO":"YES",limitUnits:ENTRY_UNITS};
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,RULE_ID,LOOKBACK_MS,HISTORY_WINDOW_MS,ENTRY_UNITS,MAX_CONTRACTS,ALLOCATION_PERCENT,stake,evidence,enabled};
