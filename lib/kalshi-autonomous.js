"use strict";
// Server-autonomous continuation (build 1048). When the phone drops
// (wifi loss) an armed server stream keeps trading its market; at the
// 285s rotation / market close it chains a fresh invocation of itself
// with the serialized arm state instead of dying with the phone.
// Strategy lines are untouched: this only re-arms the same state the
// phone would have re-armed on reconnect. Order client ids are stable
// per ticker+cycle (+attempt for sells), so a chain overlap can never
// double-buy or double-sell the same cycle.
const dz=require("./kalshi-deadzone");

// Serialize a live buy arm into the fastArm body the stream endpoint
// already accepts from the phone. A locked side re-seeds as phoneSeed
// (authenticated session; server still requires its own observed
// cross up through the level before firing; no buy limit).
function serializeFastArm(arm){
  if(!arm||arm.fired||arm.disarmed)return null;
  const body={anchorCents:arm.anchorCents,wagerCents:arm.wagerCents,
    percent:arm.percent,cycle:arm.cycle,autoSell:true,autoBuyback:true,
    bounces:0,rebuyUnits:arm.rebuyUnits,mode:arm.mode,chop:{...arm.chop}};
  if(arm.mode==="buyback"){
    if(!arm.side||!Number.isSafeInteger(arm.levelUnits))return null;
    body.side=arm.side;body.levelUnits=arm.levelUnits;
  }else if(arm.side){
    const hitAtMs=arm.hitAtMs??arm.hit?.observedAt;
    if(!Number.isSafeInteger(hitAtMs))return null;
    body.phoneSeed={side:arm.side,hitAtMs};
  }
  return body;
}
// Serialize a live sell arm. Authority is the signed buy receipt token
// (same bound the phone arm uses); without it there is no chain.
function serializeSellArm(arm,positionToken){
  if(!arm||arm.fired||arm.disarmed||typeof positionToken!=="string"||!positionToken)return null;
  return {position:positionToken,side:arm.side,
    qty:(arm.qtyUnits/100).toFixed(2),guardPassed:arm.guardPassed===true,
    mode:arm.mode,peakUnits:arm.peakUnits,chop:{...arm.chop},
    cycle:arm.cycle,attempt:arm.attempt,autoBuyback:arm.autoBuyback===true,
    anchorCents:arm.anchorCents,wagerCents:arm.wagerCents,
    percent:arm.percent,bounces:arm.bounces??0,
    fillUnits:arm.fillUnits,floorUnits:arm.floorUnits??undefined};
}
// Fresh initial arm for the next market after a flat-known close.
function rolloverFastArm({anchorCents,wagerCents,percent}){
  if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
     !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||wagerCents>14720||
     !dz.PERCENTS.includes(percent))return null;
  return {anchorCents,wagerCents,percent,cycle:1,autoSell:true,
    autoBuyback:true,bounces:0,rebuyUnits:dz.BUY_UNITS,mode:"initial",
    chop:{firstBuyAtMs:0,crossings:0,above40:null,chopActive:false}};
}
module.exports={serializeFastArm,serializeSellArm,rolloverFastArm};
