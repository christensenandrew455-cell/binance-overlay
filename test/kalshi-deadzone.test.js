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

test("reverse buyback evidence: low+3 trigger, 90c cap, NO orientation",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000);
 // YES low ask 5000, entry 5300 = low+3
 const low=q(4900,5000,close-600000),entry=q(5200,5300,close-599000);
 assert.deepEqual(s.evidence(hitPrior,hit,low,entry,
  {id:95,mirrored:false,markUnits:5300,cycle:2,percent:2,mode:"reverse"}),
  {id:95,mirrored:false,side:"YES",mode:"reverse",triggerUnits:5300,limitUnits:5300,markUnits:5300,cycle:2,percent:2});
 // Entry at/above 90 cap rejected even past trigger.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,low,q(8900,9000,close-599000),
  {id:95,mirrored:false,markUnits:5300,cycle:2,percent:2,mode:"reverse"}),{reason:"REVERSE_BUY"});
 // Entry below low+3 rejected.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,low,q(5100,5200,close-599000),
  {id:95,mirrored:false,markUnits:5300,cycle:2,percent:2,mode:"reverse"}),{reason:"REVERSE_BUY"});
 // NO side: NO ask=10000-yesBid; low NO 3000 (yesBid7000), entry NO 3300 (yesBid6700)
 const nHitPrior=q(7400,7500,close-800000),nHit=q(8000,8100,close-799000);
 const nLow=q(7000,7100,close-600000),nEntry=q(6700,6800,close-599000);
 assert.equal(s.evidence(nHitPrior,nHit,nLow,nEntry,
  {id:95,mirrored:true,markUnits:3300,cycle:3,percent:2,mode:"reverse"}).side,"NO");
 assert.equal(s.VERSION,"btc-reverse-trail5-buy3-cap90-v5");
});

test("buyLimit floors entry+2c onto valid tick, cap 89c",()=>{
 assert.equal(s.buyLimit(870),1000); // 8.7+2=10.7 invalid -> 10c
 assert.equal(s.buyLimit(790),990);
 assert.equal(s.buyLimit(5300),5500);
 assert.equal(s.buyLimit(8900),8900); // never 89.99
 assert.equal(s.buyLimit(8800),8900);
});
