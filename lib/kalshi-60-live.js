"use strict";
const VERSION="four-coin-final-minute-90-80-opposite-v1";
const RULE_ID=91;
const COINS=["BTC","ETH","SOL","XRP"];
function valid(q){
 return q&&typeof q.ticker==="string"&&/^KX(BTC|ETH|SOL|XRP)15M-[A-Za-z0-9-]+$/.test(q.ticker)&&
  Number.isFinite(Date.parse(q.closeTime))&&Number.isSafeInteger(q.observedAt)&&
  Number.isSafeInteger(q.yesBid)&&Number.isSafeInteger(q.yesAsk)&&q.yesBid>=0&&q.yesAsk<=10000&&q.yesBid<q.yesAsk&&!(q.yesBid===0&&q.yesAsk===10000)&&
  Number.isSafeInteger(q.exchangeIndex)&&q.exchangeIndex>=0;
}
function ordered(prior,entry){
 const stream=prior.streamId!==undefined||entry.streamId!==undefined;
 if(!stream)return prior.observedAt<entry.observedAt;
 return typeof prior.streamId==="string"&&prior.streamId.length>0&&prior.streamId===entry.streamId&&
  Number.isSafeInteger(prior.streamSeq)&&Number.isSafeInteger(entry.streamSeq)&&
  prior.streamSeq>0&&entry.streamSeq>prior.streamSeq&&prior.observedAt<=entry.observedAt;
}
function directEvidence(prior,entry,id,mirrored){
 if(id!==RULE_ID||typeof mirrored!=="boolean"||!valid(prior)||!valid(entry)||
    prior.ticker!==entry.ticker||prior.closeTime!==entry.closeTime||prior.exchangeIndex!==entry.exchangeIndex)return null;
 const close=Date.parse(entry.closeTime);
 if(prior.observedAt<close-120000||!ordered(prior,entry)||
    entry.observedAt<close-60000||entry.observedAt>=close)return null;
 const ask=q=>mirrored?10000-q.yesBid:q.yesAsk;
 const limitUnits=ask(entry);
 return ask(prior)>0&&ask(prior)<=1000&&limitUnits>=2000&&limitUnits<10000?{id,mirrored,side:mirrored?"NO":"YES",limitUnits}:null;
}
module.exports={VERSION,RULE_ID,COINS,directEvidence};
