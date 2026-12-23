"use strict";
// Server-autonomous continuation: when the phone drops (wifi loss) an
// armed server stream keeps trading its market; at rotation/market
// close it chains a fresh invocation with serialized arm state.
// Ineligible (fast/minute/hour-gated) markets never chain a buy arm. Order client
// ids are stable per ticker+cycle (+attempt), so chain overlap can
// never double-buy/sell the same cycle. STOP disarm never chains
// (enforced in api/stream via session disarm registry).
const dz=require("./kalshi-deadzone");

// Serialize a live buy arm into the fastArm body the stream endpoint
// accepts from the phone (flat classification seed).
function serializeFastArm(arm){
  if(!arm||arm.fired||arm.disarmed||arm.idleReason)return null;
  const body={strategyVersion:dz.VERSION,anchorCents:arm.anchorCents,
    wagerCents:arm.wagerCents,percent:arm.percent,cycle:arm.cycle,
    autoSell:true,autoRepeat:true,mode:arm.mode,linesChecksum:dz.LINES_CHECKSUM,
    crossSecond:dz.CROSS_SECOND,
    classification:dz.classificationObject({side:arm.side,hitAtMs:arm.hitAtMs,
      lastLe30AtMs:arm.lastLe30AtMs,cross40AtMs:arm.cross40AtMs,
      dt30Ms:arm.dt30Ms,eligible:arm.eligible,idleReason:arm.idleReason})};
  if(arm.side){
    if(!Number.isSafeInteger(arm.hitAtMs))return null;
    body.side=arm.side;body.hitAtMs=arm.hitAtMs;
    if(Number.isSafeInteger(arm.lastLe30AtMs))body.lastLe30AtMs=arm.lastLe30AtMs;
    if(Number.isSafeInteger(arm.cross40AtMs)){
      body.cross40AtMs=arm.cross40AtMs;body.eligible=arm.eligible===true;
    }
  }else if(arm.mode==="repeat")return null;
  return body;
}
// Serialize a live sell arm. Authority is the signed buy receipt
// token; without it there is no chain.
function serializeSellArm(arm,positionToken){
  if(!arm||arm.fired||arm.disarmed||typeof positionToken!=="string"||!positionToken)return null;
  return{strategyVersion:dz.VERSION,position:positionToken,side:arm.side,
    qty:(arm.qtyUnits/100).toFixed(2),mode:"slowbulk",peakUnits:arm.peakUnits,
    cycle:arm.cycle,attempt:arm.attempt,autoRepeat:arm.autoRepeat===true,
    anchorCents:arm.anchorCents,wagerCents:arm.wagerCents,percent:arm.percent,
    fillUnits:arm.fillUnits,floorUnits:arm.submittedFloorUnits??arm.floorUnits??undefined,
    hitAtMs:arm.hitAtMs,lastLe30AtMs:arm.lastLe30AtMs,
    cross40AtMs:arm.cross40AtMs,eligible:arm.eligible,
    linesChecksum:dz.LINES_CHECKSUM,crossSecond:dz.CROSS_SECOND,
    classification:dz.classificationObject({side:arm.side,hitAtMs:arm.hitAtMs,
      lastLe30AtMs:arm.lastLe30AtMs,cross40AtMs:arm.cross40AtMs,
      dt30Ms:arm.dt30Ms,eligible:arm.eligible})};
}
// Fresh initial arm for the next market after a flat-known close.
// Server detects hit20/classification itself on the chained stream;
// if that market turns fast/minute/hour-gated the arm idles and does not re-chain.
function rolloverFastArm({anchorCents,wagerCents,percent}){
  if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
     !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||wagerCents>14720||
     !dz.PERCENTS.includes(percent))return null;
  return{strategyVersion:dz.VERSION,anchorCents,wagerCents,percent,cycle:1,
    autoSell:true,autoRepeat:true,mode:"initial",linesChecksum:dz.LINES_CHECKSUM,crossSecond:dz.CROSS_SECOND};
}
module.exports={serializeFastArm,serializeSellArm,rolloverFastArm};
