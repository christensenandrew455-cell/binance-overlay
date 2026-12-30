"use strict";
// Server-autonomous continuation: when the phone drops (wifi loss) an
// armed server stream keeps watching its market; at rotation/market
// close it chains a fresh invocation with serialized arm state.
// Filtered leave-10 + sell-7 EMA: one buy per market, sell arm
// chains while holding, no repeats. Already-fired
// arms never chain a buy arm; the phone reconciles any position on
// reconnect. Order client ids are stable
// per ticker+cycle, so chain overlap can never double-buy. STOP
// disarm never chains (enforced in api/stream via session registry).
const dz=require("./kalshi-deadzone");

// Serialize a live buy arm into the fastArm body the stream endpoint
// accepts from the phone (flat lock seed).
function serializeFastArm(arm){
  if(!arm||arm.fired||arm.disarmed||arm.idleReason)return null;
  const body={strategyVersion:dz.VERSION,anchorCents:arm.anchorCents,
    wagerCents:arm.wagerCents,percent:arm.percent,cycle:arm.cycle,
    sizingMode:arm.sizingMode??"full",dailyNetCents:arm.dailyNetCents??0,
    firstDay:arm.firstDay===true,
    btcHistory:arm.btc?arm.btc.export(Date.now()-420000):[],
    autoSell:true,autoRepeat:false,mode:"initial",
    classification:dz.classificationObject({side:arm.side,hitAtMs:arm.hitAtMs,
      crossed30Before:arm.crossed30Before,windowAtMs:arm.windowAtMs,
      eligible:arm.eligible,idleReason:arm.idleReason})};
  if(arm.side){
    if(!Number.isSafeInteger(arm.hitAtMs))return null;
    body.side=arm.side;body.hitAtMs=arm.hitAtMs;
    if(arm.crossed30Before)body.crossed30Before=true;
  }
  return body;
}
// Sell arm chains while holding (rotation / phone gone).
function serializeSellArm(arm,positionToken){
  if(!arm||arm.fired||arm.disarmed||!positionToken)return null;
  return{position:positionToken,side:arm.side,
    qty:String(arm.qtyUnits/100),cycle:arm.cycle,attempt:arm.attempt,
    strategyVersion:dz.VERSION,sizingMode:arm.sizingMode??"full",
    anchorCents:arm.anchorCents,wagerCents:arm.wagerCents,
    percent:arm.percent,dailyNetCents:arm.dailyNetCents??0,
    firstDay:arm.firstDay===true,
    btcHistory:arm.btc?arm.btc.export(Date.now()-420000):[],
    classification:dz.classificationObject({side:arm.side,
      hitAtMs:arm.hitAtMs,eligible:arm.eligible})};
}
// Fresh initial arm for the next market after a flat-known close.
// Server detects the hit10 lock itself on the chained stream.
function rolloverFastArm(state){
  const {anchorCents,wagerCents,percent}=state??{};
  if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
     !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||
     wagerCents>dz.STAKE_CAP_CENTS||!dz.validPercent(percent))return null;
  // $2,000/day cutoff (first day exempt): no rollover buy past it.
  if(dz.dailyCutoffHit(state.dailyNetCents??0,state.firstDay===true))return null;
  return{strategyVersion:dz.VERSION,anchorCents,wagerCents,percent,cycle:1,
    sizingMode:dz.validMode(state.sizingMode)?state.sizingMode:"full",
    dailyNetCents:state.dailyNetCents??0,firstDay:state.firstDay===true,
    btcHistory:Array.isArray(state.btcHistory)?state.btcHistory:[],
    autoSell:true,autoRepeat:false,mode:"initial"};
}
module.exports={serializeFastArm,serializeSellArm,rolloverFastArm};
