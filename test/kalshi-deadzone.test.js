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
test("sentinel ask, out-of-window hit and first-buy 45c mark are rejected",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000),
  prior=q(3800,3900,close-700000),entry=q(3900,4000,close-699000);
 const opts={id:95,mirrored:false,markUnits:4000,cycle:1,percent:2};
 // yesAsk 10000 = no opposite bid, not an executable ask above 20c.
 assert.deepEqual(s.evidenceWithReason(q(0,10000,close-800000),hit,prior,entry,opts),
  {reason:"HIT_CROSS"});
 // NO side sentinel: yesBid 0 means NO ask 10000.
 assert.deepEqual(s.evidenceWithReason(
  {...q(0,100,close-800000)},q(8100,8300,close-799000),
  q(6200,6400,close-700000),q(5900,6100,close-699000),
  {...opts,mirrored:true}),{reason:"HIT_CROSS"});
 // Hit before the market opened / prior after close: not this market's cross.
 assert.deepEqual(s.evidenceWithReason(q(2400,2500,close-900001),hit,prior,entry,opts),
  {reason:"ENTRY_WINDOW"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,q(3800,3900,close),entry,opts),
  {reason:"ENTRY_WINDOW"});
 // 45c mark only after a guard sell: never cycle 1, allowed from cycle 2.
 const p45=q(4300,4400,close-700000),e45=q(4400,4500,close-699000);
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,p45,e45,{...opts,markUnits:4500}),
  {reason:"MARK_CYCLE"});
 assert.ok(s.evidence(hitPrior,hit,p45,e45,{...opts,markUnits:4500,cycle:2}));
 // Old rule ids stay rejected with a specific reason.
 for(const id of [91,94,1,0])assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,id}),{reason:"RULE"});
});
