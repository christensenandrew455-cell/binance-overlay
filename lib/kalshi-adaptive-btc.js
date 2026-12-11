"use strict";
// Exact counterpart to Android rule 93. Units are 1/10000 dollar.
// A prior signed observation must precede the current one by 180–190s.
const VERSION="btc-opposite70-daily30-target5-v1",RULE_ID=93;
const LOOKBACK_MS=180000,HISTORY_WINDOW_MS=360000;
function valid(q){
 return q&&/^KXBTC15M-[A-Za-z0-9-]+$/.test(q.ticker)&&
 Number.isSafeInteger(q.exchangeIndex)&&q.exchangeIndex>=0&&Number.isSafeInteger(q.observedAt)&&
 Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&
 q.yesBid>0&&q.yesBid<q.yesAsk&&q.yesAsk<10000;
}
function evidence(prior,q,id,mirrored){
 if(id!==RULE_ID||typeof mirrored!=="boolean"||!valid(prior)||!valid(q)||
 prior.ticker!==q.ticker||prior.closeTime!==q.closeTime||prior.exchangeIndex!==q.exchangeIndex)return null;
 const age=q.observedAt-prior.observedAt,left=Date.parse(q.closeTime)-q.observedAt;
 if(!Number.isFinite(left)||left<=0||left>LOOKBACK_MS||age<LOOKBACK_MS||age>LOOKBACK_MS+10000)return null;
 const originalMid=x=>mirrored?(x.yesBid+x.yesAsk)/2:10000-(x.yesBid+x.yesAsk)/2;
 const mid=originalMid(q);
 if(mid<6900||mid>7100||originalMid(prior)-mid<1000)return null;
 const side=mirrored?"NO":"YES",limitUnits=mirrored?10000-q.yesBid:q.yesAsk;
 return {id,mirrored,side,limitUnits};
}
const enabled=()=>process.env.KALSHI_DAILY_BTC_ENABLED==="true";
module.exports={VERSION,RULE_ID,LOOKBACK_MS,HISTORY_WINDOW_MS,evidence,enabled};
