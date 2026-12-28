"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneSellArm,autoSellArm}=require("../lib/kalshi-deadzone-sell-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime};
const open=close-900000;
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,yesBid:ask-100,yesAsk:ask});
function sellArm(extra={}){
  return new DeadZoneSellArm({claim,side:"YES",qty:"10.00",cycle:1,attempt:1,
    strategyVersion:dz.VERSION,kalshi:async()=>{throw Error("no order may be sent");},...extra});
}

test("leave-10 sell arm never fires at any price/time: hold to settlement",()=>{
  const a=sellArm();
  assert.equal(a.idleReason,"LEAVE10_HOLD_TO_SETTLEMENT_NO_SELL");
  for(const[ask,sec]of[[9000,100],[4000,500],[1000,700],[100,899],[100,600]])
    assert.equal(a.observe(q(ask,sec)),null);
  assert.equal(a.currentSellLineUnits(),null);
  assert.equal(a.autoRepeat,false);
});

test("sell submit always rejects definite, no order sent",async()=>{
  const a=sellArm();
  await assert.rejects(a.submit({side:"YES",reason:dz.SELL_REASON}),
    /SELL_DISABLED_LEAVE10_HOLD_TO_SETTLEMENT/);
});

test("autoSellArm always null: fill never arms an exit",()=>{
  assert.equal(autoSellArm({claim,record:{receipt:{filled:"10.00"},rule:{side:"YES"}},cycle:1}),null);
  assert.equal(autoSellArm({}),null);
});

test("old version / bad params rejected definite; qty cap 10000",()=>{
  assert.throws(()=>sellArm({strategyVersion:"btc-slowbulk-minutes-hours-nopurple-v15"}),/SELL_ARM_VERSION/);
  assert.throws(()=>sellArm({qty:"10000.01"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>sellArm({qty:"0.00"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>sellArm({side:"MAYBE"}),/SELL_ARM_PARAMS/);
  assert.equal(sellArm({qty:"2125.00"}).qtyUnits,212500);
});
