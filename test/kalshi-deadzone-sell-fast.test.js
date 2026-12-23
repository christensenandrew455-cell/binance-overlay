"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneSellArm,autoSellArm}=require("../lib/kalshi-deadzone-sell-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString(); // start 19:00 ET
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime};
const open=close-900000;
let seq=0;
const q=(ask,sec,bid=ask-100)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,streamId:"s",streamSeq:++seq,yesBid:bid,yesAsk:ask});
const cls={hitAtMs:open+241000,lastLe30AtMs:open+324000,cross40AtMs:open+330000,eligible:true};
function arm(extra={}){
  const calls=[];
  const a=new DeadZoneSellArm({claim,side:"YES",qty:"1.00",cycle:1,attempt:1,
    strategyVersion:dz.VERSION,now:()=>close-60000,...cls,
    kalshi:async(method,path,body)=>{calls.push([method,path,body]);
      return{order:{order_id:"o1",client_order_id:body.client_order_id,fill_count:"1.00",remaining_count:"0.00"}};},
    ...extra});
  return{a,calls};
}

test("red line sell: ask below sell line fires, at/above holds, floor line-3",async()=>{
  const{a,calls}=arm();
  // sec540 sell line 1620
  assert.equal(a.observe(q(5000,540)),null);
  assert.equal(a.observe(q(1620,540)),null); // ask == line: hold (strict <)
  const attempt=a.observe(q(1619,540,1500));
  assert.ok(attempt);assert.equal(attempt.reason,"SLOWBULK_LINE_SELL");
  assert.equal(attempt.lineUnits,1620);
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"1.00");
  assert.equal(record.floorUnits,1320); // line-3
  assert.equal(record.limitUnits,1320); // max(bid-3=1200, floor1320)
  assert.equal(calls.length,1);assert.equal(calls[0][2].reduce_only,true);
  assert.equal(a.observe(q(1000,541)),null); // one attempt per arm
});

test("sell floor held on retry: never steps down",async()=>{
  // Original floor 1320 passed; bid crashed to 500, line now lower.
  const{a}=arm({floorUnits:1320,attempt:2});
  const attempt=a.observe(q(600,600,500)); // sell line sec600=1448
  assert.ok(attempt);
  const record=await a.submit(attempt);
  assert.equal(record.floorUnits,1320);assert.equal(record.limitUnits,1320);
});

test("cutoff 796: holding never sells at/after 796, holds to settlement",()=>{
  const{a}=arm();
  assert.ok(a.observe(q(100,795,50))); // sec795 still sells
  const b=arm().a;
  assert.equal(b.observe(q(100,796,50)),null);
  assert.equal(b.idleReason,"SLOWBULK_CUTOFF_796_HOLD_TO_SETTLEMENT");
  assert.equal(b.observe(q(100,850,50)),null);
});

test("NO side: ask/bid inverted",async()=>{
  const{a,calls}=arm({side:"NO"});
  // NO ask = 10000-yesBid; sec540 line1620: yesBid 8400 => NO ask1600 <1620
  const attempt=a.observe({ticker:claim.ticker,closeTime,exchangeIndex:0,
    observedAt:open+540000,streamId:"s",streamSeq:++seq,yesBid:8400,yesAsk:8500});
  assert.ok(attempt);assert.equal(attempt.askUnits,1600);assert.equal(attempt.bidUnits,1500);
  await a.submit(attempt);assert.equal(calls[0][2].side,"bid");
});

test("old modes/version dead; invalid params definite",()=>{
  assert.throws(()=>arm({strategyVersion:undefined}),/SELL_ARM_VERSION/);
  assert.throws(()=>arm({strategyVersion:"btc-buy40-stop30-asktrail12-peakplus2cap90-nolimit-v13"}),/SELL_ARM_VERSION/);
  for(const mode of ["chop","reverse","deadzone","pure40"])
    assert.throws(()=>arm({mode}),/SELL_ARM_PARAMS/);
  assert.throws(()=>arm({qty:"0.00"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>arm({qty:"161.00"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>arm({attempt:0}),/SELL_ARM_PARAMS/);
});

test("absent bid/ask sentinel does not fire or consume arm",()=>{
  const{a}=arm();
  assert.equal(a.observe(q(1600,540,0)),null);assert.equal(a.fired,false);
  assert.ok(a.observe(q(1600,540,1500)));
});

test("autoSellArm on fill carries classification for repeat; zero-fill none",()=>{
  const kalshi=async()=>({order:{order_id:"s1",fill_count:"2.00",remaining_count:"0.00"}});
  const record={receipt:{filled:"2.00"},rule:{side:"YES"},peakUnits:4100,fillUnits:4100,...cls};
  const a=autoSellArm({claim,record,cycle:6,kalshi,
    seed:{autoRepeat:true,anchorCents:5000,wagerCents:200,percent:2}});
  assert.ok(a);assert.equal(a.cycle,6);assert.equal(a.mode,"slowbulk");
  assert.equal(a.autoRepeat,true);assert.equal(a.eligible,true);
  assert.equal(a.observe(q(5000,540)),null);
  assert.ok(a.observe(q(1600,540,1500)));
  assert.equal(autoSellArm({claim,record:{...record,receipt:{filled:"0.00"}},cycle:1,kalshi}),null);
  // Without eligible classification, sell still arms but no auto-repeat.
  const b=autoSellArm({claim,record:{receipt:{filled:"1.00"},rule:{side:"YES"}},cycle:1,kalshi,
    seed:{autoRepeat:true,anchorCents:5000,wagerCents:200,percent:2}});
  assert.equal(b.autoRepeat,false);
});

test("STOP-disarmed sell arm never fires/submits",async()=>{
  const{a}=arm();a.disarm();
  assert.equal(a.observe(q(1000,540,900)),null);
  await assert.rejects(a.submit({side:"YES",reason:dz.SELL_REASON,bidUnits:900,lineUnits:1620}),
    /SELL_ARM_SUPERSEDED/);
});

test("sell zero-fill verified against fills",async()=>{
  const{a}=arm({kalshi:async(method,path,body)=>{
    if(method==="POST")return{order:{order_id:"o1",client_order_id:body.client_order_id,fill_count:"0.00",remaining_count:"0.00"}};
    if(path.startsWith("/portfolio/fills"))return{fills:[{fill_id:"f1",order_id:"o1",ticker:claim.ticker,exchange_index:0,book_side:"ask",count_fp:"1.00",
      yes_price_dollars:"0.1500",no_price_dollars:"0.8500",fee_cost:"0.016000"}],cursor:""};
    throw Error("unexpected "+path);}});
  const record=await a.submit(a.observe(q(1600,540,1500)));
  assert.equal(record.receipt.filled,"1.00");assert.equal(record.receipt.zeroFillCorrected,true);
});
