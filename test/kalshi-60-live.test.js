"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {directEvidence,RULE_ID}=require("../lib/kalshi-60-live");
const {conservativeBudget}=require("../lib/kalshi-pattern-execution");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(left,yesBid,yesAsk,ticker="KXBTC15M-TEST")=>({ticker,closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:close-left,yesBid,yesAsk});
test("both sides, real signed anchor, final-minute entry only",()=>{
 const p=q(100000,9000,9100),e=q(50000,8000,8100);
 assert.deepEqual(directEvidence(p,e,RULE_ID,true),{id:RULE_ID,mirrored:true,side:"NO",limitUnits:2000});
 assert.equal(directEvidence(q(100000,900,1000),q(50000,1900,2000),RULE_ID,false).side,"YES");
 assert.equal(directEvidence(p,q(60001,8000,8100),RULE_ID,true),null);
 assert.equal(directEvidence(p,q(0,8000,8100),RULE_ID,true),null);
 assert.equal(directEvidence(q(120001,9000,9100),e,RULE_ID,true),null);
 assert.equal(directEvidence(q(100000,8900,9000),e,RULE_ID,true),null);
 assert.equal(directEvidence(p,q(50000,8100,8200),RULE_ID,true),null);
 assert.equal(directEvidence(p,q(50000,8000,8100,"KXETH15M-TEST"),RULE_ID,true),null);
 for(const coin of ["BTC","ETH","SOL","XRP"])assert.ok(directEvidence(q(100000,9000,9100,"KX"+coin+"15M-TEST"),q(50000,8000,8100,"KX"+coin+"15M-TEST"),RULE_ID,true));
});
test("25-cent budget can buy a 20c contract including fee reserve",()=>{
 const b={equityCents:500,cashCents:500,exchangeCashCents:500,anchorCents:500,wagerCents:25,openExposureCents:0,manual:true,feeReserveUnits:200};
 assert.equal(conservativeBudget({...b,limitUnits:2000}).maxCount,1);
 assert.equal(conservativeBudget({...b,limitUnits:2400}).maxCount,0);
});

test("one-sided signed evidence can only buy the real executable ask",()=>{
 assert.equal(directEvidence(q(100000,9000,10000),q(50000,8000,10000),RULE_ID,true).limitUnits,2000);
 assert.equal(directEvidence(q(100000,0,1000),q(50000,0,2000),RULE_ID,false).limitUnits,2000);
 assert.equal(directEvidence(q(100000,0,1000),q(50000,8000,10000),RULE_ID,false),null);
 assert.equal(directEvidence(q(100000,9000,10000),q(50000,0,2000),RULE_ID,true),null);
 assert.equal(directEvidence(q(100000,9000,10000),q(50000,0,10000),RULE_ID,true),null);
});

test("same-millisecond streaming changes retain strict signed ordering",()=>{
 const p={...q(50000,9000,10000),streamId:"a",streamSeq:1};
 const e={...q(50000,8000,10000),streamId:"a",streamSeq:2};
 assert.equal(directEvidence(p,e,RULE_ID,true).limitUnits,2000);
 assert.equal(directEvidence(p,{...e,streamSeq:1},RULE_ID,true),null);
 assert.equal(directEvidence(p,{...e,streamId:"b"},RULE_ID,true),null);
 assert.equal(directEvidence(p,q(49000,8000,10000),RULE_ID,true),null);
});
