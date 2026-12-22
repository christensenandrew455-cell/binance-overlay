"use strict";
const test=require("node:test");const assert=require("node:assert");
const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
const close=new Date(Date.now()+600000).toISOString();
function arm(seed){return new DeadZoneFastArm({claim:{ticker:"KXBTC15M-26DEC181415-15",exchangeIndex:0,closeTime:close},
 anchorCents:8500,wagerCents:850,percent:10,cycle:1,seed,
 kalshi:async()=>{throw Error("no order in observe test")},readFunds:async()=>({})});}
function sample(yesBid,yesAsk,at=Date.now()){return {ticker:"KXBTC15M-26DEC181415-15",closeTime:close,exchangeIndex:0,
 observedAt:at,exchangeAt:at,streamId:"s",streamSeq:1,yesBid,yesAsk};}
test("phoneSeed: no fire below 40, fires cross into 40",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:Date.now()-60000});
 assert.equal(a.observe(sample(3400,3500)),null);
 const att=a.observe(sample(3900,4000));assert.ok(att);assert.equal(att.phoneSeed,true);
});
test("phoneSeed: jump already 41 on first sample fires level",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:Date.now()-60000});
 assert.ok(a.observe(sample(4000,4100)));
});
test("phoneSeed: first sample 45 level-fires (no limit)",()=>{
 const a=arm({side:"YES",phoneSeed:true,hitAtMs:Date.now()-60000});
 assert.ok(a.observe(sample(4400,4500)));
});
test("phoneSeed: NO side inverted",()=>{
 const a=arm({side:"NO",phoneSeed:true,hitAtMs:Date.now()-60000});
 assert.equal(a.observe(sample(6500,6600)),null); // NO ask 35
 assert.ok(a.observe(sample(6000,6100))); // NO ask 40
});
test("phoneSeed: stale hit rejected",()=>{
 assert.throws(()=>arm({side:"YES",phoneSeed:true,hitAtMs:Date.now()-3600000}),/FAST_ARM_SEED/);
});
