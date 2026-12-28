"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const s=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(yesBid,yesAsk,at)=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:at,yesBid,yesAsk});

test("maker-30 identity and constants",()=>{
 assert.equal(s.VERSION,"btc-maker30-hit10-5min-v16");
 assert.equal(s.RULE_ID,95); // ledger id kept; VERSION is the gate
 assert.equal(s.HIT_UNITS,1000);assert.equal(s.BUY_UNITS,3000);
 assert.equal(s.WINDOW_MS,300000);
 assert.equal(s.MAX_CONTRACTS,833);assert.equal(s.MIN_BUDGET_CENTS,30);
 assert.equal(s.STAKE_CAP_CENTS,25000);
 assert.deepEqual(s.PERCENTS,[1,2,5,10]);assert.equal(s.DEFAULT_PERCENT,5);
 assert.equal(s.buyLimit(),3000);assert.equal(s.sizingUnits(),3000);
});

test("stake: exact percent, never rounds up, $250 cap",()=>{
 assert.equal(s.stake(6000,5),300); // $60 at 5% = $3.00
 assert.equal(s.stake(6000),300); // default 5%
 assert.equal(s.stake(8500,2),170);assert.equal(s.stake(47,1),0);
 assert.equal(s.stake(1000000,5),25000); // cap
 assert.equal(s.stake(500000,10),25000); // cap
 assert.equal(s.stake(499999,5),24999); // floor, under cap
 assert.throws(()=>s.stake(6000,3),/INVALID_RISK_STATE/);
});

test("contracts: floor(wager/30), cap 833, wager bounds",()=>{
 assert.equal(s.contractsFor(30),1);
 assert.equal(s.contractsFor(29),0); // too small: must not trade
 assert.equal(s.contractsFor(300),10);
 assert.equal(s.contractsFor(25000),833);
 assert.equal(s.contractsFor(24990),833);
 assert.throws(()=>s.contractsFor(25001),/INVALID_WAGER/);
 assert.throws(()=>s.contractsFor(-1),/INVALID_WAGER/);
});

test("window: 5-0 min left inclusive start, exclusive close",()=>{
 assert.equal(s.windowStartMs(close),close-300000);
 assert.equal(s.inWindow(close,close-300001),false);
 assert.equal(s.inWindow(close,close-300000),true);
 assert.equal(s.inWindow(close,close-1),true);
 assert.equal(s.inWindow(close,close),false);
});

// YES: hit10 cross at close-660s, entry in window ask 25c.
const hitPrior=q(1400,1500,close-660000),hit=q(900,1000,close-659000);
const prior=q(1900,2000,close-301000),entry=q(2400,2500,close-299000);
const opts={id:95,mirrored:false,markUnits:3000,cycle:1,percent:5};

test("evidence: hit10 cross + window entry ask<30 + mark 3000",()=>{
 const r=s.evidence(hitPrior,hit,prior,entry,opts);
 assert.equal(r.side,"YES");assert.equal(r.triggerUnits,3000);
 assert.equal(r.limitUnits,3000);assert.equal(r.markUnits,3000);
 assert.equal(r.resting,true);assert.equal(r.eligible,true);
 assert.equal(r.hitAtMs,close-659000);assert.equal(r.windowAtMs,close-299000);
 assert.equal(r.cross40AtMs,close-299000); // compat alias = window time
});

test("evidence rejects: wrong mark/rule/mode, crossed-before flag",()=>{
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,markUnits:3975}),{reason:"MARK"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,id:94}),{reason:"RULE"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,mode:"repeat"}),{reason:"PARAMS"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,crossed30Before:true}),
  {reason:"CROSSED30_BEFORE_WINDOW"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,eligible:false}),
  {reason:"CROSSED30_BEFORE_WINDOW"});
});

test("evidence rejects: no hit10 cross, entry outside window, ask>=30",()=>{
 // No cross: ask stays above 10c.
 assert.deepEqual(s.evidenceWithReason(q(1400,1500,close-660000),q(1400,1500,close-659000),prior,entry,opts),
  {reason:"HIT_CROSS"});
 // Entry before the window (5 min left not reached).
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,q(2400,2500,close-300001),opts),
  {reason:"NOT_IN_WINDOW"});
 // Entry ask exactly 30c: cannot place maker, missed.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,q(2900,3000,close-299000),opts),
  {reason:"ENTRY_ASK"});
 // Prior already >=30c: 30 was reached before this entry.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,q(3400,3500,close-301000),entry,opts),
  {reason:"CROSSED30"});
});

test("classification shape kept, maker-30 semantics, round-trip",()=>{
 const locked=s.classificationObject({side:"YES",hitAtMs:123,eligible:null});
 assert.deepEqual(locked,{classified:false,eligible:false,ineligibleReason:null,
  side:"YES",dt30Ms:null,hit20AtMs:123,hit40AtMs:0});
 const crossed=s.classificationObject({side:"NO",hitAtMs:123,crossed30Before:true,
  eligible:false,idleReason:"MAKER30_INELIGIBLE_CROSSED30_BEFORE_WINDOW"});
 assert.equal(crossed.classified,true);assert.equal(crossed.eligible,false);
 assert.equal(crossed.ineligibleReason,"CROSSED30_BEFORE_WINDOW");
 assert.deepEqual(s.parseClassification(crossed),
  {side:"NO",hitAtMs:123,windowAtMs:undefined,cross40AtMs:undefined,
   crossed30Before:true,eligible:false});
 const placed=s.classificationObject({side:"YES",hitAtMs:123,windowAtMs:456,eligible:true});
 assert.equal(placed.hit40AtMs,456);assert.equal(placed.eligible,true);
 assert.deepEqual(s.parseClassification(placed),
  {side:"YES",hitAtMs:123,windowAtMs:456,cross40AtMs:456,
   crossed30Before:undefined,eligible:true});
 assert.deepEqual(s.parseClassification(null),{});
});
