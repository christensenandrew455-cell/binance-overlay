"use strict";
const test=require("node:test"),assert=require("node:assert/strict"),s=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(yesBid,yesAsk,at)=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:at,yesBid,yesAsk});
test("hit 20 then cross up 40 evidence, percent stake",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000),
  prior=q(3800,3900,close-700000),entry=q(3900,4000,close-699000);
 assert.deepEqual(s.evidence(hitPrior,hit,prior,entry,{id:95,mirrored:false,markUnits:4000,cycle:1,percent:2}),
  {id:95,mirrored:false,side:"YES",mode:"initial",triggerUnits:4000,limitUnits:9900,markUnits:4000,cycle:1,percent:2});
 assert.equal(s.evidence(hitPrior,hit,prior,entry,{id:94,mirrored:false,markUnits:4000,cycle:1,percent:2}),null);
 // NO buy limit: cross 40 with ask already 68 (or 92) still buys.
 assert.equal(s.evidence(hitPrior,hit,prior,q(6700,6800,close-699000),{id:95,mirrored:false,markUnits:4000,cycle:1,percent:2}).limitUnits,9900);
 assert.ok(s.evidence(hitPrior,hit,prior,q(9100,9200,close-699000),{id:95,mirrored:false,markUnits:4000,cycle:1,percent:2}));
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
  {id:95,mirrored:true,side:"NO",mode:"initial",triggerUnits:4000,limitUnits:9900,markUnits:4000,cycle:1,percent:2});
 // Same-ms without streamSeq (across rotations) also orders by non-decreasing time.
 const strip=q=>{const{streamId,streamSeq,...rest}=q;return rest;};
 assert.ok(s.evidence(strip(hitPrior),strip(hit),strip(prior),strip(entry),
  {id:95,mirrored:true,markUnits:4000,cycle:2,percent:2}));
 // Out-of-order sequence is still rejected, with a diagnosable reason.
 assert.deepEqual(
  s.evidenceWithReason(hit,hitPrior,prior,entry,{id:95,mirrored:true,markUnits:4000,cycle:1,percent:2}),
  {reason:"ORDER"});
 // NO cross gapping to 43 also buys (no limit); below-mark entry rejects.
 assert.ok(s.evidence(hitPrior,hit,prior,nq(4300,t+90000,501),
   {id:95,mirrored:true,markUnits:4000,cycle:1,percent:2}));
 assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,prior,nq(3900,t+90000,501),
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

test("buyback evidence: peak+2 cap90 cross, NO orientation",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000);
 // Peak was 60, level 58: prior ask 57, entry 58
 const prior=q(5600,5700,close-600000),entry=q(5700,5800,close-599000);
 assert.deepEqual(s.evidence(hitPrior,hit,prior,entry,
  {id:95,mirrored:false,markUnits:5800,cycle:2,percent:2,mode:"buyback"}),
  {id:95,mirrored:false,side:"YES",mode:"buyback",triggerUnits:5800,limitUnits:9900,markUnits:5800,cycle:2,percent:2});
 // 90 is a cap, not a cancel: level 9000 valid (peak 96 -> 90),
 // above cap rejected. Stop sell peak 41 arms buyback 43.
 assert.ok(s.evidence(hitPrior,hit,q(8800,8900,close-600000),q(8900,9000,close-599000),
  {id:95,mirrored:false,markUnits:9000,cycle:2,percent:2,mode:"buyback"}));
 for(const markUnits of [9100,9200])assert.deepEqual(
  s.evidenceWithReason(hitPrior,hit,prior,entry,{id:95,mirrored:false,markUnits,cycle:2,percent:2,mode:"buyback"}),
  {reason:"PARAMS"});
 // Entry gapped past level still buys (no limit, trigger 87 fills 95);
 // entry below level / falling into level rejected.
 assert.ok(s.evidence(hitPrior,hit,q(8500,8600,close-600000),q(9400,9500,close-599000),
  {id:95,mirrored:false,markUnits:8700,cycle:2,percent:2,mode:"buyback"}));
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,q(5600,5700,close-599000),
  {id:95,mirrored:false,markUnits:5800,cycle:2,percent:2,mode:"buyback"}),{reason:"BUYBACK_CROSS"});
 // NO side: NO ask=10000-yesBid; prior NO 57 (yesBid4300), entry NO 58 (yesBid4200)
 const nHitPrior=q(7400,7500,close-800000),nHit=q(8000,8100,close-799000);
 // Stop-sell buyback evidence: peak 41, level 43, prior 42, entry 43.
 assert.deepEqual(s.evidence(hitPrior,hit,q(4100,4200,close-600000),q(4200,4300,close-599000),
  {id:95,mirrored:false,markUnits:4300,cycle:2,percent:2,mode:"buyback"}),
  {id:95,mirrored:false,side:"YES",mode:"buyback",triggerUnits:4300,limitUnits:9900,markUnits:4300,cycle:2,percent:2});
 assert.equal(s.buybackLevel(4100),4300);assert.equal(s.buybackLevel(8500),8700);
 assert.equal(s.buybackLevel(9600),9000);assert.equal(s.buybackLevel(8800),9000);
 assert.equal(s.evidence(nHitPrior,nHit,q(4300,4400,close-600000),q(4200,4300,close-599000),
  {id:95,mirrored:true,markUnits:5800,cycle:3,percent:2,mode:"buyback"}).side,"NO");
 assert.equal(s.VERSION,"btc-buy40-stop30-asktrail12-peakplus2cap90-nolimit-v13");assert.equal(s.TRAIL_UNITS,1200);assert.equal(s.BUYBACK_UNITS,200);assert.equal(s.TRAIL_ARM_OFFSET_UNITS,1600);
});
test("chop removed: observeChop inert",()=>{const c=s.validChop({firstBuyAtMs:100000,crossings:0,above40:true,chopActive:false},1000000);s.observeChop(c,3900,101000);assert.equal(c.crossings,0);});
test("no buy limit: order price 99c, sizing reference trigger+2",()=>{
 assert.equal(s.buyLimit(4000),9900);assert.equal(s.buyLimit(8700),9900);
 assert.equal(s.NO_LIMIT_UNITS,9900);assert.equal(s.sizingUnits(4000),4200);
 assert.equal(s.sizingUnits(9000),9200);
});

test("rebuy mark is 40 only, no climbing, no cap",()=>{
 const hitPrior=q(2400,2500,close-800000),hit=q(1900,2000,close-799000);
 assert.equal(s.evidence(hitPrior,hit,q(3800,3900,close-700000),q(3900,4000,close-699000),{id:95,mirrored:false,markUnits:4000,cycle:99,percent:2}).triggerUnits,4000);
 for(const markUnits of [4100,4200,4800])assert.deepEqual(s.evidenceWithReason(hitPrior,hit,q(3800,3900,close-700000),q(3900,4000,close-699000),{id:95,mirrored:false,markUnits,cycle:2,percent:2}),{reason:"PARAMS"});
 assert.equal(s.rebuyUnits(9),4000);
});
