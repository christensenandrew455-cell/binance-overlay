"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const dz=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z"),closeTime=new Date(close).toISOString(),open=close-900000; // start 19:00 ET
const claim={ticker:"KXBTC15M-26DEC181415-15",exchangeIndex:0,closeTime};
function arm(seed){return new DeadZoneFastArm({claim,anchorCents:8500,wagerCents:850,percent:10,cycle:1,seed,
 strategyVersion:dz.VERSION,now:()=>close-60000,kalshi:async()=>{throw Error("no order in observe test")},readFunds:async()=>({})});}
const q=(ask,sec)=>({ticker:claim.ticker,closeTime,exchangeIndex:0,observedAt:open+sec*1000,
 streamId:"s",streamSeq:sec,yesBid:ask-100,yesAsk:ask});

test("phoneSeed locked side + last<=30: server classifies cross40 slow",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:open+241000,lastLe30AtMs:open+324000});
 assert.equal(a.observe(q(3500,327)),null);
 assert.equal(a.observe(q(4000,330)),null);assert.equal(a.eligible,true);
 assert.equal(a.observe(q(3900,539)),null);
 assert.ok(a.observe(q(4100,540))); // blue cross sec540 line3975
});
test("phoneSeed without last<=30 and price already >30: unknown stands down",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:open+241000});
 assert.equal(a.observe(q(3500,327)),null);
 assert.equal(a.observe(q(4000,330)),null);
 assert.equal(a.idleReason,"SLOWBULK_INELIGIBLE_DT30_UNKNOWN");
 assert.equal(a.observe(q(9000,600)),null);
});
test("phoneSeed stale hit / no hit time rejected",()=>{
 assert.throws(()=>arm({side:"YES",phoneSeed:true,hitAtMs:open-3600000}),/FAST_ARM_SEED/);
 assert.throws(()=>arm({side:"YES",phoneSeed:true}),/FAST_ARM_SEED/);
});
test("signed hit seed validated: no-hit seed rejected",()=>{
 const hitPrior=q(5000,240),hit=q(5000,241);
 assert.throws(()=>arm({side:"YES",hitPrior,hit}),/FAST_ARM_SEED/);
 const ok=arm({side:"YES",hitPrior:q(2100,240),hit:q(2000,241),lastLe30AtMs:open+324000});
 assert.equal(ok.observe(q(4000,330)),null);assert.equal(ok.eligible,true);
});
