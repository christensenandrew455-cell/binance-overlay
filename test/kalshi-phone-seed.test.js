"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString(),open=close-900000;
const claim={ticker:"KXBTC15M-26DEC181415-15",exchangeIndex:0,closeTime,targetUsd:100000};
const {BtcSeries}=require("../lib/kalshi-btc");
function passingBtc(){const b=new BtcSeries();
  for(let t=close-1200000;t<=close-140000;t+=1000)
    b.push(t,100000+((t-(close-1200000))/1000)*0.01);
  return b;}
function arm(seed){return new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,cycle:1,seed,
 strategyVersion:dz.VERSION,btc:passingBtc(),now:()=>close-60000,kalshi:async()=>{throw Error("no order in observe test")},readFunds:async()=>({})});}
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,observedAt:open+sec*1000,
 streamId:"s",streamSeq:sec,yesBid:ask-100,yesAsk:ask});

test("phoneSeed locked side: server watches locked side for leave",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:open+241000});
 assert.equal(a.observe(q(900,500)),null); // watching, still under
 assert.equal(a.observe(q(2000,600)),null); // leave too early
 assert.equal(a.observe(q(900,749)),null);
 const attempt=a.observe(q(1430,751)); // leave in last 150s
 assert.ok(attempt);assert.equal(attempt.rule.side,"YES");
 assert.equal(a.observe(q(900,752)),null);
 assert.equal(a.observe(q(1500,753)),null); // once
});

test("phoneSeed never leaves back up: no buy",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:open+241000});
 assert.equal(a.observe(q(900,800)),null);
 assert.equal(a.observe(q(500,899)),null);
 assert.equal(a.fired,false);
});

test("phoneSeed stale hit / no hit time rejected",()=>{
 assert.throws(()=>arm({side:"YES",phoneSeed:true,hitAtMs:open-3600000}),/FAST_ARM_SEED/);
 assert.throws(()=>arm({side:"YES",phoneSeed:true}),/FAST_ARM_SEED/);
});

test("signed hit seed validated: hit10 cross required",()=>{
 const hitPrior=q(5000,240),hit=q(5000,241);
 assert.throws(()=>arm({side:"YES",hitPrior,hit}),/FAST_ARM_SEED/);
 // Slow-bulk hit20 seed (ask 2000) no longer locks.
 assert.throws(()=>arm({side:"YES",hitPrior:q(2100,240),hit:q(2000,241)}),/FAST_ARM_SEED/);
 const ok=arm({side:"YES",hitPrior:q(1500,240),hit:q(1000,241)});
 assert.equal(ok.hitAtMs,open+241000);
 assert.equal(ok.observe(q(900,749)),null);assert.ok(ok.observe(q(1430,751)));
});
