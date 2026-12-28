"use strict";
// Server-autonomous continuation: when the phone drops (wifi loss) an
// armed server stream keeps watching its market; at rotation/market
// close it chains a fresh invocation with serialized arm state.
// Leave-10: one buy per market, no sells, no repeats. Already-fired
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
    autoSell:false,autoRepeat:false,mode:"initial",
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
// No sells in leave-10: a sell arm never chains.
function serializeSellArm(){return null;}
// Fresh initial arm for the next market after a flat-known close.
// Server detects the hit10 lock itself on the chained stream.
function rolloverFastArm({anchorCents,wagerCents,percent}){
  if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
     !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||
     wagerCents>dz.STAKE_CAP_CENTS||
     !dz.PERCENTS.includes(percent))return null;
  return{strategyVersion:dz.VERSION,anchorCents,wagerCents,percent,cycle:1,
    autoSell:false,autoRepeat:false,mode:"initial"};
}
module.exports={serializeFastArm,serializeSellArm,rolloverFastArm};
