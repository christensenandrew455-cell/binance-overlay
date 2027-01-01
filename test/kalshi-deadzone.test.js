"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const s=require("../lib/kalshi-deadzone");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(yesBid,yesAsk,at)=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:at,yesBid,yesAsk});

test("leave-10 identity and constants",()=>{
 assert.equal(s.VERSION,"btc-leave10-filtered-sell7ema-24h-v27");
 assert.equal(s.RULE_ID,95);
 assert.equal(s.HIT_UNITS,1000);assert.equal(s.BUY_UNITS,9900);
 assert.equal(s.WINDOW_MS,150000);
 assert.equal(s.MAX_CONTRACTS,10000);assert.equal(s.MIN_BUDGET_CENTS,11);
 assert.equal(s.STAKE_CAP_CENTS,30400);
 assert.deepEqual(s.PERCENTS,[1,2,5,10,15,20,30,40,50]);assert.equal(s.DEFAULT_PERCENT,5);
 assert.equal(s.SELL_UNITS,700);assert.equal(s.DAILY_PROFIT_CAP_CENTS,200000);
 assert.equal(s.SELL_REASON,"SELL7_EMA10_FALLING");
 assert.equal(s.buyLimit(),9900);assert.equal(s.sizingUnits(1430),1430);
});

test("stake: exact percent, never rounds up, $304 cap",()=>{
 assert.equal(s.stake(6000,5),300);
 assert.equal(s.stake(6000),300);
 assert.equal(s.stake(8500,2),170);assert.equal(s.stake(47,1),0);
 assert.equal(s.stake(1000000,5),30400);
 assert.equal(s.stake(500000,10),30400);
 assert.equal(s.stake(607999,5),30399);
 assert.equal(s.stake(6000,3),180); // fractional/effective percents ok
 assert.throws(()=>s.stake(6000,51),/INVALID_RISK_STATE/); // max 50% ever
 assert.throws(()=>s.stake(6000,0),/INVALID_RISK_STATE/);
});

test("contracts: floor(stake/ask), too small = 0, wager bounds",()=>{
 assert.equal(s.contractsFor(300,1430),20); // $3.00 at 14.3c
 assert.equal(s.contractsFor(30400,1430),2125); // $304 cap at 14.3c
 assert.equal(s.contractsFor(10,1010),0); // too small: must not trade
 assert.equal(s.contractsFor(11,1010),1);
 assert.equal(s.contractsFor(30400,9900),307); // no max price: 99c ask still buys
 assert.throws(()=>s.contractsFor(30401,1430),/INVALID_WAGER/);
 assert.throws(()=>s.contractsFor(-1,1430),/INVALID_WAGER/);
 assert.throws(()=>s.contractsFor(300,0),/INVALID_ASK/);
});

test("window: 150-0s left inclusive start, exclusive close",()=>{
 assert.equal(s.windowStartMs(close),close-150000);
 assert.equal(s.inWindow(close,close-150001),false);
 assert.equal(s.inWindow(close,close-150000),true);
 assert.equal(s.inWindow(close,close-1),true);
 assert.equal(s.inWindow(close,close),false);
});

// YES: hit10 cross early, prior ask 9c, entry leaves to 14.3c at 149s left.
const hitPrior=q(1400,1500,close-660000),hit=q(800,900,close-659000);
const prior=q(800,900,close-150000),entry=q(1330,1430,close-149000);
const opts={id:95,mirrored:false,markUnits:1430,cycle:1,percent:5};

test("evidence: hit10 cross + leave crossing in window, mark = entry ask",()=>{
 const r=s.evidence(hitPrior,hit,prior,entry,opts);
 assert.equal(r.side,"YES");assert.equal(r.triggerUnits,1430);
 assert.equal(r.limitUnits,9900);assert.equal(r.markUnits,1430);
 assert.equal(r.resting,false);assert.equal(r.eligible,true);
 assert.equal(r.hitAtMs,close-659000);assert.equal(r.windowAtMs,close-149000);
});

test("evidence: no max buy price, leave to 60c still valid",()=>{
 const e=q(5900,6000,close-149000);
 const r=s.evidence(hitPrior,hit,prior,e,{...opts,markUnits:6000});
 assert.equal(r.triggerUnits,6000);assert.equal(r.limitUnits,9900);
});

test("evidence rejects: wrong mark/rule/mode",()=>{
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,markUnits:3975}),{reason:"MARK"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,id:94}),{reason:"RULE"});
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,entry,{...opts,mode:"repeat"}),{reason:"PARAMS"});
});

test("evidence rejects: no hit10 cross, leave too early, no leave crossing",()=>{
 assert.deepEqual(s.evidenceWithReason(q(1400,1500,close-660000),q(1400,1500,close-659000),prior,entry,opts),
  {reason:"HIT_CROSS"});
 // Leave crossing with >150s left: no buy.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,q(800,900,close-151000),q(1330,1430,close-150001),opts),
  {reason:"NOT_IN_WINDOW"});
 // Prior already above 10c: not a leave crossing.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,q(1100,1200,close-150000),entry,opts),
  {reason:"PRIOR_NOT_LE_10"});
 // Entry still at/below 10c: has not left.
 assert.deepEqual(s.evidenceWithReason(hitPrior,hit,prior,q(900,1000,close-149000),{...opts,markUnits:1000}),
  {reason:"ENTRY_NOT_LEAVE"});
});

test("classification shape kept, round-trip",()=>{
 const locked=s.classificationObject({side:"YES",hitAtMs:123,eligible:null});
 assert.deepEqual(locked,{classified:false,eligible:false,ineligibleReason:null,
  side:"YES",dt30Ms:null,hit20AtMs:123,hit40AtMs:0});
 const placed=s.classificationObject({side:"YES",hitAtMs:123,windowAtMs:456,eligible:true});
 assert.equal(placed.hit40AtMs,456);assert.equal(placed.eligible,true);
 assert.deepEqual(s.parseClassification(placed),
  {side:"YES",hitAtMs:123,windowAtMs:456,cross40AtMs:456,
   crossed30Before:undefined,eligible:true});
 assert.deepEqual(s.parseClassification(null),{});
});

test("sizing: full automatic 50% under $3000, ~$200 at/above; custom chosen %",()=>{
 assert.equal(s.stakeFor(6000,"full"),3000); // $60 -> $30
 assert.equal(s.stakeFor(299999,"full"),30400); // 50% capped $304
 assert.equal(s.stakeFor(300000,"full"),20000); // ~$200/buy
 assert.equal(s.stakeFor(1000000,"full"),20000);
 assert.equal(s.stakeFor(6000,"custom",5),300);
 assert.equal(s.stakeFor(6000,"custom",50),3000);
 assert.throws(()=>s.stakeFor(6000,"custom",51),/INVALID_RISK_STATE/);
 assert.ok(Math.abs(s.effectivePercent(300000,"full")-6.6667)<0.001);
 assert.equal(s.effectivePercent(6000,"full"),50);
});
test("daily cutoff: $2000 net, first day exempt",()=>{
 assert.equal(s.dailyCutoffHit(199999,false),false);
 assert.equal(s.dailyCutoffHit(200000,false),true);
 assert.equal(s.dailyCutoffHit(99999999,true),false);
 assert.equal(s.dailyCutoffHit(-5000,false),false);
});
