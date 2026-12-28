"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString(),open=close-900000;
const claim={ticker:"KXBTC15M-26DEC181415-15",exchangeIndex:0,closeTime};
function arm(seed){return new DeadZoneFastArm({claim,anchorCents:6000,wagerCents:300,percent:5,cycle:1,seed,
 strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{throw Error("no order in observe test")},readFunds:async()=>({})});}
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,observedAt:open+sec*1000,
 streamId:"s",streamSeq:sec,yesBid:ask-100,yesAsk:ask});

test("phoneSeed locked side: server watches crossed-30 and window",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:open+241000});
 assert.equal(a.observe(q(2000,500)),null);
 assert.equal(a.observe(q(2900,599)),null);
 const attempt=a.observe(q(2500,600)); // window, ask<30: place resting
 assert.ok(attempt);assert.equal(attempt.rule.side,"YES");
 assert.equal(a.observe(q(2500,601)),null); // once
});

test("phoneSeed crossed 30 before window observed server-side: idle",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:open+241000});
 assert.equal(a.observe(q(3100,500)),null);
 assert.equal(a.idleReason,"MAKER30_INELIGIBLE_CROSSED30_BEFORE_WINDOW");
 assert.equal(a.observe(q(2000,600)),null);
});

test("phoneSeed crossed30Before flag: born idle",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:open+241000,crossed30Before:true});
 assert.equal(a.eligible,false);
 assert.equal(a.observe(q(2000,600)),null);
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
 assert.ok(ok.observe(q(2500,600)));
});
