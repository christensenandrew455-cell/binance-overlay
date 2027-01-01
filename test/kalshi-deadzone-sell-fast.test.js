"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneSellArm,autoSellArm}=require("../lib/kalshi-deadzone-sell-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString();
const claim={ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime,targetUsd:100000};
const {BtcSeries}=require("../lib/kalshi-btc");
function fallingBtc(){const b=new BtcSeries();
  for(let t=close-600000;t<=close;t+=1000)b.push(t,100050-((t-(close-600000))/1000)*0.1);
  return b;}
function risingBtc(){const b=new BtcSeries();
  for(let t=close-600000;t<=close;t+=1000)b.push(t,99950+((t-(close-600000))/1000)*0.1);
  return b;}
const open=close-900000;
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,
  observedAt:open+sec*1000,yesBid:ask-100,yesAsk:ask});
function sellArm(extra={}){
  return new DeadZoneSellArm({claim,side:"YES",qty:"10.00",cycle:1,attempt:1,
    strategyVersion:dz.VERSION,kalshi:async()=>{throw Error("no order may be sent");},...extra});
}

test("sell at bid<=7c only if BTC EMA10 falling 15s",()=>{
  // bid = ask-100 in q(): ask 800 -> bid 700 = 7c
  const a=sellArm({btc:fallingBtc()});
  assert.equal(a.observe(q(900,600)),null); // bid 8c: no sell
  const attempt=a.observe(q(800,601)); // bid 7c + EMA falling
  assert.ok(attempt);assert.equal(attempt.reason,"SELL7_EMA10_FALLING");
  assert.equal(attempt.bidUnits,700);
  assert.equal(a.currentSellLineUnits(),700);
  assert.equal(a.autoRepeat,false);
  // EMA rising: hold even at bid 1c
  const b=sellArm({btc:risingBtc()});
  assert.equal(b.observe(q(200,600)),null);
  // No BTC data: hold, never sell blind
  const c=sellArm();
  assert.equal(c.observe(q(200,600)),null);
});

test("sell submit places IOC sell at bid, 1c floor",async()=>{
  const calls=[];
  const a=sellArm({btc:fallingBtc(),now:()=>close-60000,kalshi:async(method,path,body)=>{
    calls.push([method,path,body]);
    return{order:{order_id:"sell-1",client_order_id:body.client_order_id,
      fill_count:body.count,remaining_count:"0.00",status:"executed"}};}});
  const attempt=a.observe(q(800,601));assert.ok(attempt);
  const record=await a.submit(attempt);
  const order=calls[0][2];
  assert.equal(order.side,"ask"); // YES sellassert.equal(order.count,"10.00");
  assert.equal(record.receipt.filled,"10.00");
  assert.equal(record.reason,"SELL7_EMA10_FALLING");
});

test("autoSellArm arms exit on buy fill",()=>{
  const buyArm={claim,side:"YES",cycle:1,anchorCents:6000,wagerCents:3000,
    percent:50,sizingMode:"full",dailyNetCents:0,firstDay:true,
    hitAtMs:open+241000,btc:fallingBtc(),kalshi:async()=>{}};
  const a=autoSellArm({receipt:{filled:"10.00"},fillUnits:1100},buyArm,buyArm.btc);
  assert.ok(a);assert.equal(a.qtyUnits,1000);assert.equal(a.side,"YES");
  assert.equal(autoSellArm({receipt:{filled:"0.00"}},buyArm),null);
});

test("old version / bad params rejected definite; qty cap 10000",()=>{
  assert.throws(()=>sellArm({strategyVersion:"btc-slowbulk-minutes-hours-nopurple-v15"}),/SELL_ARM_VERSION/);
  assert.throws(()=>sellArm({qty:"10000.01"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>sellArm({qty:"0.00"}),/SELL_ARM_PARAMS/);
  assert.throws(()=>sellArm({side:"MAYBE"}),/SELL_ARM_PARAMS/);
  assert.equal(sellArm({qty:"2125.00"}).qtyUnits,212500);
});

test("sell gate delay is recorded: first bid<=7c vs trigger (live 2027-01-01 00:27)",()=>{
  // EMA rising at first bid<=7c: hold, but record the moment.
  const b=sellArm({btc:risingBtc()});
  assert.equal(b.observe(q(700,600)),null); // bid 6c, gate closed
  assert.equal(b.firstLe7.bidUnits,600);
  assert.equal(b.firstLe7.falling,false);
  assert.ok(b.firstLe7.emaNow>b.firstLe7.emaAgo);
  // Gate open: attempt carries firstLe7 + trigger EMA values.
  const a=sellArm({btc:fallingBtc()});
  const attempt=a.observe(q(250,610)); // bid 1.5c, gate open
  assert.ok(attempt);assert.equal(attempt.bidUnits,150);
  assert.equal(attempt.sellGate.firstLe7.bidUnits,150);
  assert.ok(attempt.sellGate.emaNow<=attempt.sellGate.emaAgo);
});
