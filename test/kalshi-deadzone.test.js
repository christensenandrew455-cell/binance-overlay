"use strict";
const test=require("node:test"),assert=require("node:assert/strict"),s=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(yesBid,yesAsk,at)=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:at,yesBid,yesAsk});
test("hit 20 then cross up 40 evidence, percent stake",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000),
  prior=q(3800,3900,close-700000),entry=q(3900,4000,close-699000);
 assert.deepEqual(s.evidence(hitPrior,hit,prior,entry,{id:95,mirrored:false,markUnits:4000,cycle:1,percent:2}),
  {id:95,mirrored:false,side:"YES",limitUnits:4000,markUnits:4000,cycle:1,percent:2});
 assert.equal(s.evidence(hitPrior,hit,prior,entry,{id:94,mirrored:false,markUnits:4000,cycle:1,percent:2}),null);
 assert.equal(s.evidence(hitPrior,hit,prior,q(4300,4400,close-699000),{id:95,mirrored:false,markUnits:4000,cycle:1,percent:2}),null);
 assert.equal(s.stake(8500,2),170);assert.equal(s.stake(8500,10),850);
 assert.equal(s.stake(1000,2),20); // $10 at 2%: exact percent, no floor, cannot trade
 assert.equal(s.percentStake(1000,2),20);
 assert.equal(s.stake(1000,5),50); // 5% of $10 fits 1 contract
 assert.equal(s.stake(46,10),4);
 assert.equal(s.stake(47,1),0); // no rounding up to 47c
});
test("live 2026-12-17 regression: NO hit/cross pairs in same millisecond",()=>{
 // NO ask = 10000-yesBid. Live: hit NO 21->20, cross NO 38->41, with
 // consecutive orderbook deltas sharing an observedAt millisecond.
 const nq=(noAsk,at,seq)=>({ticker:"KXBTC15M-26DEC171900-00",
  closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:at,
  streamId:"stream-1",streamSeq:seq,yesBid:10000-noAsk,yesAsk:10100-noAsk});
 const t=close-420000;
 const hitPrior=nq(2100,t,100),hit=nq(2000,t,101),
  prior=nq(3800,t+90000,500),entry=nq(4100,t+90000,501);
 assert.deepEqual(
  s.evidence(hitPrior,hit,prior,entry,{id:95,mirrored:true,markUnits:4000,cycle:1,percent:2}),
  {id:95,mirrored:true,side:"NO",limitUnits:4000,markUnits:4000,cycle:1,percent:2});
 // Same-ms without streamSeq (across rotations) also orders by non-decreasing time.
 const strip=q=>{const{streamId,streamSeq,...rest}=q;return rest;};
 assert.ok(s.evidence(strip(hitPrior),strip(hit),strip(prior),strip(entry),
  {id:95,mirrored:true,markUnits:4000,cycle:2,percent:2}));
 // Out-of-order sequence is still rejected, with a diagnosable reason.
 assert.deepEqual(
  s.evidenceWithReason(hit,hitPrior,prior,entry,{id:95,mirrored:true,markUnits:4000,cycle:1,percent:2}),
  {reason:"ORDER"});
 assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,prior,nq(4300,t+90000,501),
   {id:95,mirrored:true,markUnits:4000,cycle:1,percent:2}),
  {reason:"BUY_CROSS"});
});
