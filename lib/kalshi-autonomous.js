"use strict";
// Server-only continuation (Andrew 2026-12-31): the phone only
// STARTs/STOPs. The server stream watches/trades on its own
// internet; at rotation/market close/any upstream fault it chains
// a fresh invocation with serialized arm state, phone dark or not.
// Phone wifi drops create no review hold and never block the chain.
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
    equityAnchorCents:arm.equityAnchorCents??null,dayKey:arm.dayKey??null,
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
    equityAnchorCents:arm.equityAnchorCents??null,dayKey:arm.dayKey??null,
    btcHistory:arm.btc?arm.btc.export(Date.now()-420000):[],
    classification:dz.classificationObject({side:arm.side,
      hitAtMs:arm.hitAtMs,eligible:arm.eligible})};
}
// ET calendar day key for the server-side daily reset.
function etDayKey(nowMs=Date.now()){
  return new Intl.DateTimeFormat("en-CA",{timeZone:"America/New_York",
    year:"numeric",month:"2-digit",day:"2-digit"}).format(new Date(nowMs));
}
// Fresh initial arm for the next market after a close (flat known,
// or holding a closed-market position that settles on Kalshi).
// Server detects the hit10 lock itself on the chained stream.
// Sizing stays server-side with the phone dark: when the caller
// supplies fresh real equity, anchor and daily net move by the
// equity delta since the last anchor point (custom test balance
// tracks real P&L dollar-for-dollar), the wager is recomputed
// from the new anchor, and a new ET day resets daily net and
// clears the first-day exemption.
function rolloverFastArm(state){
  let {anchorCents,wagerCents,percent}=state??{};
  let dailyNetCents=state?.dailyNetCents??0;
  let firstDay=state?.firstDay===true;
  let equityAnchorCents=state?.equityAnchorCents??null;
  const mode=dz.validMode(state?.sizingMode)?state.sizingMode:"full";
  const nowMs=Number.isSafeInteger(state?.nowMs)?state.nowMs:Date.now();
  const dayKey=etDayKey(nowMs);
  if(state?.dayKey&&state.dayKey!==dayKey){
    dailyNetCents=0;firstDay=false;
  }
  if(Number.isSafeInteger(state?.equityCents)&&state.equityCents>=0&&
     Number.isSafeInteger(equityAnchorCents)){
    const delta=state.equityCents-equityAnchorCents;
    if(Number.isSafeInteger(anchorCents))anchorCents+=delta;
    if(state?.dayKey===dayKey)dailyNetCents+=delta;
    equityAnchorCents=state.equityCents;
    if(Number.isSafeInteger(anchorCents)&&anchorCents>0&&dz.validPercent(percent)){
      wagerCents=dz.stakeFor(anchorCents,mode,percent);
      percent=dz.effectivePercent(anchorCents,mode,percent);
    }
  }
  if(!Number.isSafeInteger(anchorCents)||anchorCents<=0||
     !Number.isSafeInteger(wagerCents)||wagerCents<dz.MIN_BUDGET_CENTS||
     wagerCents>dz.STAKE_CAP_CENTS||!dz.validPercent(percent))return null;
  // $2,000/day cutoff (first day exempt): no rollover buy past it.
  if(dz.dailyCutoffHit(dailyNetCents,firstDay))return null;
  return{strategyVersion:dz.VERSION,anchorCents,wagerCents,percent,cycle:1,
    sizingMode:mode,
    dailyNetCents,firstDay,equityAnchorCents,dayKey,
    btcHistory:Array.isArray(state.btcHistory)?state.btcHistory:[],
    autoSell:true,autoRepeat:false,mode:"initial"};
}
module.exports={serializeFastArm,serializeSellArm,rolloverFastArm,etDayKey};
