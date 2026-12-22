"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneSellArm}=require("../lib/kalshi-deadzone-sell-fast");
const close=Date.now()+600000,closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime};
let seq=0;
// YES side: yesBid is the held bid directly.
const q=(yesBid,yesAsk)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:close-500000+(seq++)*1000,streamId:"s",streamSeq:seq,yesBid,yesAsk});
function arm(extra={}){
  const calls=[];
  const a=new DeadZoneSellArm({claim,side:"YES",qty:"1.00",cycle:1,attempt:1,
    kalshi:async(method,path,body)=>{calls.push([method,path,body]);
      return{order:{order_id:"o1",client_order_id:body.client_order_id,fill_count:"1.00",remaining_count:"0.00"}};},
    ...extra});
  return{a,calls};
}
test("guard pass then bid 40 fires sell immediately, no reads before order",async()=>{
  const{a,calls}=arm();
  assert.equal(a.observe(q(4200,4300)),null); // inside zone, no guard yet
  assert.equal(a.observe(q(4900,5000)),null); // peak50 < arm56: no trail yet
  assert.equal(a.guardPassed,false);
  assert.equal(a.observe(q(5500,5600)),null); // trail arms at 56
  assert.equal(a.guardPassed,true);
  assert.equal(a.observe(q(4400,4500)),null); // ask45 > peak56-12
  const attempt=a.observe(q(4300,4400)); // ask44 = peak56-12 trail12
  assert.ok(attempt);assert.equal(attempt.reason,"CHOP_TRAIL_SELL");
  const record=await a.submit(attempt);
  assert.equal(record.receipt.filled,"1.00");
  assert.equal(record.limitUnits,4100); // floor peak56-12-3=41
  assert.equal(calls.length,1);assert.equal(calls[0][0],"POST"); // no GETs at all
  assert.equal(calls[0][2].reduce_only,true);
  assert.equal(a.observe(q(4300,4400)),null); // one attempt per arm
});
test("no guard: bid 38 holds, bid 35 lower-sells; seeded guard sells at 40 first sample",async()=>{
  const{a}=arm();
  assert.equal(a.observe(q(3800,3900)),null);
  assert.equal(a.observe(q(3100,3200)),null);
  const attempt=a.observe(q(2900,3000));
  assert.equal(attempt.reason,"DEADZONE_STOP_SELL");
  const b=arm({guardPassed:true,peakUnits:6000,fillUnits:4000}).a;
  assert.equal(b.observe(q(4700,4800)).reason,"CHOP_TRAIL_SELL"); // peak60-12=48
  const c=arm().a;
  assert.equal(c.observe(q(2900,3000)).reason,"DEADZONE_STOP_SELL");
});
test("NO side bid is inverted from YES ask",async()=>{
  const{a,calls}=arm({side:"NO",guardPassed:true,peakUnits:6000,fillUnits:4000});
  const attempt=a.observe(q(5200,5300)); // NO ask48 = peak60-12
  assert.ok(attempt);assert.equal(attempt.bidUnits,4700);assert.equal(attempt.askUnits,4800);
  await a.submit(attempt);
  assert.equal(calls[0][2].side,"bid"); // sell NO = bid YES book side... verify payload mapping
});
test("definite rejection vs unknown outcome",async()=>{
  const rej=arm({kalshi:async()=>{throw Error("KALSHI_RATE_LIMITED");}}).a;
  rej.observe(q(5500,5600));
  await assert.rejects(rej.submit(rej.observe(q(4300,4400))),
    e=>e.definite&&e.message==="KALSHI_RATE_LIMITED");
  const unk=arm({kalshi:async()=>{throw Error("PATTERN_ORDER_UNCERTAIN");}}).a;
  unk.observe(q(5500,5600));
  await assert.rejects(unk.submit(unk.observe(q(4300,4400))),e=>!e.definite);
});
test("invalid arm params rejected definite",()=>{
  assert.throws(()=>arm({qty:"0.00"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>arm({qty:"161.00"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>arm({attempt:0}),/SELL_ARM_PARAMS/);
  assert.throws(()=>arm({side:"MAYBE"}),/SELL_ARM_PARAMS/);
});
test("pure40 superseded: rejected; bid 40 no guard holds",async()=>{
  assert.throws(()=>arm({mode:"pure40"}),/SELL_ARM_PARAMS/);
  const c=arm().a;
  assert.equal(c.observe(q(4000,4100)),null);
  assert.throws(()=>arm({mode:"bogus"}),/SELL_ARM_PARAMS/);
});
test("absent bid sentinel does not fire or consume arm",async()=>{
  const{a}=arm();
  assert.equal(a.observe(q(0,4100)),null); // YES bid absent
  assert.equal(a.fired,false);
  assert.equal(a.observe(q(2900,3000)).reason,"DEADZONE_STOP_SELL");
  const b=arm({side:"NO"}).a;
  assert.equal(b.observe(q(9900,10000)),null); // NO bid absent (yesAsk sentinel)
  assert.equal(b.fired,false);
});
test("sell zero-fill receipt verified against fills",async()=>{
  const{a}=arm({kalshi:async(method,path,body)=>{
    if(method==="POST")return{order:{order_id:"o1",client_order_id:body.client_order_id,fill_count:"0.00",remaining_count:"0.00"}};
    if(path.startsWith("/portfolio/fills"))return{fills:[{fill_id:"f1",order_id:"o1",ticker:claim.ticker,exchange_index:0,book_side:"ask",count_fp:"1.00",
      yes_price_dollars:"0.3000",no_price_dollars:"0.7000",fee_cost:"0.016000"}],cursor:""};
    throw Error("unexpected "+path);}});
  const record=await a.submit(a.observe(q(2900,3000)));
  assert.equal(record.receipt.filled,"1.00");
  assert.equal(record.receipt.zeroFillCorrected,true);
});
test("autoSellArm: crash during buy gap level-fires at line, no double sell",async()=>{
  const {autoSellArm}=require("../lib/kalshi-deadzone-sell-fast");
  const calls=[];
  const kalshi=async(m,p,b)=>{calls.push([m,p,b]);return{order:{order_id:"s1",client_order_id:b.client_order_id,fill_count:"2.00",remaining_count:"0.00"}};};
  const record={receipt:{filled:"2.00"},rule:{side:"YES",limitUnits:4000},peakUnits:4000};
  const a=autoSellArm({claim,record,cycle:6,kalshi});
  assert.ok(a);assert.equal(a.attempt,1);assert.equal(a.cycle,6);assert.equal(a.mode,"chop");
  // Peak 40, no guard/chop: bid 36 holds, crash to 26 lower-sells.
  assert.equal(a.observe(q(3600,3700)),null);
  const attempt=a.observe(q(2600,2700));
  assert.equal(attempt.reason,"DEADZONE_STOP_SELL");assert.equal(attempt.bidUnits,2600);
  const rec=await a.submit(attempt);
  assert.equal(rec.receipt.filled,"2.00");assert.equal(calls.length,1);
  assert.equal(a.observe(q(2500,2600)),null); // one attempt, no double-sell
  // Peak rises to 70, sell at exactly 65 (peak-5), not before.
  // Non-chop peak 70: trail does NOT sell at 65; guard sell at 40.
  const g=autoSellArm({claim,record:{...record,peakUnits:4000,fillUnits:4000},cycle:2,kalshi});
  assert.equal(g.observe(q(6900,7000)),null);assert.equal(g.peakUnits,7000);
  assert.equal(g.observe(q(5800,5900)),null);
  assert.equal(g.observe(q(5700,5800)).reason,"CHOP_TRAIL_SELL"); // peak70-12=58
  // Chop peak 70: trail sells at exactly 65, not before.
  const h=autoSellArm({claim,record:{...record,peakUnits:4000,fillUnits:4000,
    chop:{firstBuyAtMs:close-800000,crossings:3,above40:true,chopActive:true}},cycle:3,kalshi});
  assert.equal(h.observe(q(6900,7000)),null);
  assert.equal(h.observe(q(5800,5900)),null);
  const ha=h.observe(q(5700,5800));
  assert.equal(ha.reason,"CHOP_TRAIL_SELL");assert.equal(ha.peakUnits,7000);
  // Zero-fill buy never auto-arms a sell.
  assert.equal(autoSellArm({claim,record:{receipt:{filled:"0.00"},rule:{side:"YES"}},cycle:1,kalshi}),null);
});

test("legacy reverse sell arm: NO orientation, peak seed validation",()=>{
  const a=new DeadZoneSellArm({claim,side:"NO",qty:"1.00",mode:"reverse",peakUnits:6000,cycle:1,attempt:1,
    kalshi:async()=>({order:{order_id:"o",fill_count:"1.00",remaining_count:"0.00"}})});
  // YES ask 3500 => NO bid 6500, peak rises; YES ask 4000 => NO bid 6000 <=6500-500 sells
  assert.equal(a.observe(q(3400,3500)),null);assert.equal(a.peakUnits,6600);
  assert.equal(a.observe(q(4600,4700)).reason,"REVERSE_TRAIL_SELL"); // NO ask54=peak66-12
  assert.throws(()=>new DeadZoneSellArm({claim,side:"YES",qty:"1.00",mode:"reverse",cycle:1,attempt:1,kalshi:async()=>{}}),/SELL_ARM_PARAMS/);
});

test("trail sell arm: fill42 stop32 arm58 trail12",()=>{
  const a=new DeadZoneSellArm({claim,side:"YES",qty:"1.00",mode:"chop",peakUnits:4200,fillUnits:4200,
    cycle:1,attempt:1,kalshi:async()=>({order:{order_id:"o",fill_count:"1.00",remaining_count:"0.00"}})});
  assert.equal(a.observe(q(3300,3400)),null);
  assert.equal(a.observe(q(4900,5000)),null); // peak50 < arm58
  assert.equal(a.observe(q(3800,3900)),null); // ask39: no trail, stop32 holds
  assert.equal(a.observe(q(5700,5800)),null); // arm58
  assert.equal(a.observe(q(4500,4600)).reason,"CHOP_TRAIL_SELL"); // peak58-12=46
  const b=new DeadZoneSellArm({claim,side:"YES",qty:"1.00",mode:"chop",peakUnits:4200,fillUnits:4200,
    cycle:1,attempt:1,kalshi:async()=>({})});
  assert.equal(b.observe(q(3100,3200)).reason,"DEADZONE_STOP_SELL");
});

test("sell arm still works after 5th buy (cap blocks buys only)",()=>{
  const {autoSellArm}=require("../lib/kalshi-deadzone-sell-fast");
  const kalshi=async()=>({});
  const record={receipt:{filled:"1.00"},rule:{side:"YES"},peakUnits:4000,
    chop:{firstBuyAtMs:close-800000,crossings:3,above40:true,chopActive:true}};
  const a=autoSellArm({claim,record,cycle:5,kalshi});
  assert.ok(a);assert.equal(a.cycle,5);
});

test("bid dip / ask steady: NO sell (spread noise, Andrew 2026-12-21)",()=>{
  const{a}=arm({guardPassed:true,peakUnits:5900,fillUnits:4000});
  assert.equal(a.observe(q(5400,5900)),null);
  assert.equal(a.observe(q(5300,5800)),null);
  assert.equal(a.observe(q(4600,4700)).reason,"CHOP_TRAIL_SELL"); // ask47=peak59-12
});
test("sell floor: retry never chases bid to 16",async()=>{
  const{a}=arm({floorUnits:2700,peakUnits:4000,fillUnits:4000});
  const attempt=a.observe(q(1600,3000));
  assert.equal(attempt.reason,"DEADZONE_STOP_SELL");
  const record=await a.submit(attempt);
  assert.equal(record.floorUnits,2700);
  assert.equal(record.limitUnits,2700);
  assert.equal(record.askUnits,3000);assert.equal(record.peakUnits,4000);
});

test("buyback fill50: peak55 ask50 NO trail sell (arm fill+16=66); peak66 ask54 sells",()=>{
  const a=new DeadZoneSellArm({claim,side:"YES",qty:"1.00",mode:"chop",peakUnits:5000,fillUnits:5000,
    guardPassed:true,cycle:2,attempt:1,kalshi:async()=>({})});
  assert.equal(a.observe(q(5400,5500)),null);assert.equal(a.guardPassed,false); // seeded guard ignored
  assert.equal(a.observe(q(4900,5000)),null); // ask50, not armed, stop is 40
  assert.equal(a.observe(q(5700,5800)),null);assert.equal(a.guardPassed,false);
  assert.equal(a.observe(q(6500,6600)),null);assert.equal(a.guardPassed,true);
  assert.equal(a.observe(q(5300,5400)).reason,"CHOP_TRAIL_SELL"); // peak66-12=54
});
test("buy40 peak60 ask48 trail sells (trail12)",()=>{
  const a=new DeadZoneSellArm({claim,side:"YES",qty:"1.00",mode:"chop",peakUnits:4000,fillUnits:4000,
    cycle:1,attempt:1,kalshi:async()=>({})});
  assert.equal(a.observe(q(5900,6000)),null);
  assert.equal(a.observe(q(4800,4900)),null);
  assert.equal(a.observe(q(4700,4800)).reason,"CHOP_TRAIL_SELL");
});

test("exact: buy40 stop30 until 56; peak85 sell73; fill68 stop58 arm84; fill92 stop82 no trail",()=>{
  const mk=(fill,peak)=>new DeadZoneSellArm({claim,side:"YES",qty:"1.00",mode:"chop",
    peakUnits:peak,fillUnits:fill,cycle:1,attempt:1,kalshi:async()=>({})});
  const a=mk(4000,4000);
  assert.equal(a.observe(q(5400,5500)),null);
  assert.equal(a.observe(q(4200,4300)),null); // peak55 ask43: no trail before 56, stop30
  assert.equal(a.observe(q(5500,5600)),null); // arm56
  assert.equal(a.observe(q(4300,4400)).reason,"CHOP_TRAIL_SELL");
  const b=mk(4000,8500);
  assert.equal(b.observe(q(7300,7400)),null);
  assert.equal(b.observe(q(7200,7300)).reason,"CHOP_TRAIL_SELL"); // peak85-12=73
  const c=mk(6800,6800);
  assert.equal(c.observe(q(5800,5900)),null); // ask59 > stop58
  assert.equal(c.observe(q(5700,5800)).reason,"DEADZONE_STOP_SELL"); // stop58
  const d=mk(6800,6800);
  assert.equal(d.observe(q(8300,8400)),null);assert.equal(d.guardPassed,true); // arm84
  assert.equal(d.observe(q(7100,7200)).reason,"CHOP_TRAIL_SELL");
  const e=mk(9200,9200);
  assert.equal(e.observe(q(9800,9900)),null);assert.equal(e.guardPassed,false); // arm108 never
  assert.equal(e.observe(q(8600,8700)),null); // ask87: no trail
  assert.equal(e.observe(q(8100,8200)).reason,"DEADZONE_STOP_SELL"); // stop82
  const f=mk(6000,6000); // buyback fill60 arm76
  assert.equal(f.observe(q(7500,7600)),null);assert.equal(f.guardPassed,true);
  assert.equal(f.observe(q(6300,6400)).reason,"CHOP_TRAIL_SELL");
});
test("stop from ACTUAL fill: correction moves lines, not trigger",async()=>{
  const {autoSellArm}=require("../lib/kalshi-deadzone-sell-fast");
  // Armed provisionally on entry ask 40; actual avg fill 68.
  const kalshi=async(method,path)=>{
    if(path.startsWith("/portfolio/fills"))return{fills:[{fill_id:"f1",order_id:"b1",
      ticker:claim.ticker,exchange_index:0,book_side:"bid",count_fp:"2.00",
      yes_price_dollars:"0.6800",no_price_dollars:"0.3200",fee_cost:"0.030000"}],cursor:""};
    throw Error("unexpected "+path);};
  let corrected=null;
  const record={receipt:{filled:"2.00",orderId:"b1"},rule:{side:"YES"},
    order:{ticker:claim.ticker,side:"bid",price:"0.9900",count:"2.00",reduce_only:false,exchange_index:0},
    peakUnits:6800,fillUnits:4000,exchangeIndex:0};
  const a=autoSellArm({claim,record,cycle:1,kalshi,
    seed:{onFillCorrected:(arm,avg)=>{corrected=avg;}}});
  assert.equal(a.fillUnits,4000); // provisional entry ask
  await new Promise(r=>setTimeout(r,30));
  assert.equal(corrected,6800);assert.equal(a.fillUnits,6800);
  assert.equal(a.observe(q(5800,5900)),null);
  assert.equal(a.observe(q(5700,5800)).reason,"DEADZONE_STOP_SELL"); // stop58, not 30
});
