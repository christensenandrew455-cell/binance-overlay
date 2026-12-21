"use strict";
const test=require("node:test"),assert=require("node:assert/strict"),s=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(yesBid,yesAsk,at)=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:at,yesBid,yesAsk});
test("hit 20 then cross up 40 evidence, percent stake",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000),
  prior=q(3800,3900,close-700000),entry=q(3900,4000,close-699000);
 assert.deepEqual(s.evidence(hitPrior,hit,prior,entry,{id:95,mirrored:false,markUnits:4000,cycle:1,percent:2}),
  {id:95,mirrored:false,side:"YES",mode:"initial",triggerUnits:4000,limitUnits:4000,markUnits:4000,cycle:1,percent:2});
 assert.equal(s.evidence(hitPrior,hit,prior,entry,{id:94,mirrored:false,markUnits:4000,cycle:1,percent:2}),null);
 assert.equal(s.evidence(hitPrior,hit,prior,q(4300,4400,close-699000),{id:95,mirrored:false,markUnits:4000,cycle:1,percent:2}),null);
 assert.equal(s.stake(8500,2),170);assert.equal(s.stake(8500,10),850);
 assert.equal(s.stake(1000,2),20); // $10 at 2%: exact percent, no floor, cannot trade
 assert.equal(s.percentStake(1000,2),20);
 assert.equal(s.stake(1000,5),50); // 5% of $10 fits 1 contract
 assert.equal(s.stake(46,10),4);
 assert.equal(s.stake(47,1),0); // no rounding up to 42c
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
  {id:95,mirrored:true,side:"NO",mode:"initial",triggerUnits:4000,limitUnits:4000,markUnits:4000,cycle:1,percent:2});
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
test("sentinel ask, out-of-window hit and any 45c mark are rejected",()=>{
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
 // No 45c re-entry: a 45c mark is rejected at every cycle.
 const p45=q(4300,4400,close-700000),e45=q(4400,4500,close-699000);
 for(const cycle of [1,2,3,10])assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,p45,e45,{...opts,markUnits:4500,cycle}),
  {reason:"PARAMS"});
 assert.equal(s.MIN_BUDGET_CENTS,42);
 // Old rule ids stay rejected with a specific reason.
 for(const id of [91,94,1,0])assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,id}),{reason:"RULE"});
});

test("buyback evidence: peak-2 cross, level<90, NO orientation",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000);
 // Peak was 60, level 58: prior ask 57, entry 58
 const prior=q(5600,5700,close-600000),entry=q(5700,5800,close-599000);
 assert.deepEqual(s.evidence(hitPrior,hit,prior,entry,
  {id:95,mirrored:false,markUnits:5800,cycle:2,percent:2,mode:"buyback"}),
  {id:95,mirrored:false,side:"YES",mode:"buyback",triggerUnits:5800,limitUnits:5800,markUnits:5800,cycle:2,percent:2});
 // Level at/above 90 rejected (model cap), level below 43 impossible.
 for(const markUnits of [9000,9200,4200])assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,prior,entry,{id:95,mirrored:false,markUnits,cycle:2,percent:2,mode:"buyback"}),
  {reason:"PARAMS"});
 // Entry gapped past level+2 rejected; entry below level rejected.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,q(6000,6100,close-599000),
  {id:95,mirrored:false,markUnits:5800,cycle:2,percent:2,mode:"buyback"}),{reason:"BUYBACK_CROSS"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,q(5600,5700,close-599000),
  {id:95,mirrored:false,markUnits:5800,cycle:2,percent:2,mode:"buyback"}),{reason:"BUYBACK_CROSS"});
 // NO side: NO ask=10000-yesBid; prior NO 57 (yesBid4300), entry NO 58 (yesBid4200)
 const nHitPrior=q(7400,7500,close-800000),nHit=q(8000,8100,close-799000);
 assert.equal(s.evidence(nHitPrior,nHit,q(4300,4400,close-600000),q(4200,4300,close-599000),
  {id:95,mirrored:true,markUnits:5800,cycle:3,percent:2,mode:"buyback"}).side,"NO");
 assert.equal(s.VERSION,"btc-chop-trail5-peak2-climb2-max5-v8");
});
test("chop counting: 3 crossings in 3m latch, window expires",()=>{
 const c=s.validChop({firstBuyAtMs:100000,crossings:0,above40:true,chopActive:false},100000+900000);
 s.observeChop(c,3900,101000);s.observeChop(c,4100,102000);
 assert.equal(c.crossings,2);assert.equal(c.chopActive,false);
 s.observeChop(c,3900,103000);assert.equal(c.chopActive,true);
 const late=s.validChop({firstBuyAtMs:100000,crossings:2,above40:true,chopActive:false},100000+900000);
 s.observeChop(late,3900,100000+180001);assert.equal(late.crossings,2);
 assert.equal(s.validChop({firstBuyAtMs:0,crossings:0,above40:null,chopActive:true},900000),null);
});
test("buyLimit floors trigger+2c onto valid tick",()=>{
 assert.equal(s.buyLimit(870),1000); // 8.7+2=10.7 invalid -> 10c
 assert.equal(s.buyLimit(5800),6000);
 assert.equal(s.buyLimit(8900),9100); // buyback level<90, limit may pass 90
 assert.equal(s.buyLimit(8950),9150); // 0.1c ticks above 90
});

test("climbing rebuy marks 42/44/46/48 accepted, others rejected",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000);
 for(const markUnits of [4200,4400,4600,4800]){
  const prior=q(markUnits-200,markUnits-100,close-700000),entry=q(markUnits-100,markUnits,close-699000);
  assert.equal(s.evidence(hitPrior,hit,prior,entry,{id:95,mirrored:false,markUnits,cycle:2,percent:2}).triggerUnits,markUnits);
 }
 for(const markUnits of [4100,4300,4500,5000])assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,q(3800,3900,close-700000),q(3900,4000,close-699000),
   {id:95,mirrored:false,markUnits,cycle:2,percent:2}),{reason:"PARAMS"});
 assert.equal(s.rebuyUnits(0),4000);assert.equal(s.rebuyUnits(1),4200);
 assert.equal(s.rebuyUnits(4),4800);assert.equal(s.rebuyUnits(9),4800); // cap
});
