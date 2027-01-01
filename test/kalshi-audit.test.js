"use strict";
// Last-150s market audit registry (Andrew 2026-12-31).
const test=require("node:test"),assert=require("node:assert/strict");
const audit=require("../lib/kalshi-audit");

test("audit records once per market, lists by chain and since",()=>{
  audit._clear();
  const a={ticker:"KXBTC15M-X",closeTime:"2026-12-31T23:00:00Z",at:1000,
    side:"YES",eligible:false,idleReason:"FILTERED_BTC_FALLING_60S",
    filter:{ok:false,reason:"BTC_FALLING_60S"},
    rows:[[150,10,90.1,49000,49010],[149,11,89.1,49005,49011]]};
  assert.equal(audit.record("chain1",a,2000),true);
  assert.equal(audit.record("chain1",a,3000),true); // duplicate ignored
  assert.equal(audit.list("chain1",0,4000).length,1);
  assert.equal(audit.list("chain1",1500,4000).length,0);
  assert.equal(audit.list("other",0,4000).length,0);
  assert.equal(audit.record(null,a,2000),false);
  audit._clear();
});

test("early empty partial does not poison final audit (live 1099)",()=>{
  audit._clear();
  const base={ticker:"KXBTC15M-26DEC311915-15",closeTime:"2027-01-01T00:15:00Z"};
  // 19:00 supersede partial: nulls, no rows, not final
  audit.record("c",{...base,at:1000,targetUsd:null,side:null,hitAtMs:null,
    eligible:null,idleReason:null,buyFired:false,sellFired:false,filter:null,
    final:false,endReason:"SESSION_EXPIRED",rows:[]},2000);
  // final at close: bought+sold, rows, filter values
  audit.record("c",{...base,at:5000,targetUsd:49327.74,side:"NO",hitAtMs:4000,
    eligible:true,idleReason:null,buyFired:true,sellFired:true,
    filter:{ok:true,distanceUsd:-12.5},final:true,endReason:"MARKET_CLOSED",
    rows:[[150,1,89,11,49300,49310,89,11],[149,2,88,12,49305,49312,88.5,11.5]]},6000);
  const [a]=audit.list("c",0,7000);
  assert.equal(a.final,true);assert.equal(a.side,"NO");
  assert.equal(a.buyFired,true);assert.equal(a.sellFired,true);
  assert.equal(a.targetUsd,49327.74);assert.equal(a.rows.length,2);
  assert.equal(a.endReason,"MARKET_CLOSED");
  // rows merge across partials, deduped by secLeft
  audit.record("c",{...base,at:5500,final:false,rows:[[148,3,87,13,49308,49314,88,12],[149,9,1,99,1,1,1,1]]},6500);
  const [b]=audit.list("c",0,7000);
  assert.equal(b.rows.length,3);assert.equal(b.final,true);
  assert.equal(b.rows.find(r=>r[0]===149)[1],9);
  audit._clear();
});

test("final audit with null filter keeps recorded filter decision",()=>{
  audit._clear();
  const base={ticker:"KXBTC15M-26DEC312045-45",closeTime:"2027-01-01T01:45:00Z"};
  audit.record("c",{...base,at:1000,side:"YES",eligible:false,
    idleReason:"FILTERED_BTC_TOO_FAR_FROM_TARGET",
    filter:{ok:false,reason:"BTC_TOO_FAR_FROM_TARGET",distanceUsd:80},
    final:false,rows:[]},2000);
  audit.record("c",{...base,at:5000,side:"YES",eligible:null,idleReason:null,
    filter:null,final:true,endReason:"MARKET_CLOSED",
    rows:[[150,1,89,11,49300,49310,89,11]]},6000);
  const [a]=audit.list("c",0,7000);
  assert.equal(a.eligible,false);
  assert.equal(a.idleReason,"FILTERED_BTC_TOO_FAR_FROM_TARGET");
  assert.equal(a.filter.distanceUsd,80);assert.equal(a.rows.length,1);
  audit._clear();
});

test("classified filtered verdict survives blank final (live 1120 22:15)",()=>{
  audit._clear();
  const base={ticker:"KXBTC15M-26DEC312215-15",closeTime:"2027-01-01T03:15:00Z"};
  // In-tick classification captured at 22:11:26, stream then ends.
  audit.record("c",{...base,at:1000,side:"YES",hitAtMs:900,eligible:false,
    idleReason:"FILTERED_BTC_TOO_FAR_FROM_TARGET",
    filter:{ok:false,reason:"BTC_TOO_FAR_FROM_TARGET",distanceUsd:96},
    final:false,rows:[[150,1,89,11,49300,49310,89,11]]},2000);
  // Final audit from a stream that never saw the lock: all blank.
  audit.record("c",{...base,at:5000,side:null,hitAtMs:null,eligible:null,
    idleReason:null,filter:null,final:true,endReason:"MARKET_CLOSED",
    rows:[[0,2,99,1,49400,49410,99,1]]},6000);
  const [a]=audit.list("c",0,7000);
  assert.equal(a.side,"YES");assert.equal(a.hitAtMs,900);
  assert.equal(a.eligible,false);
  assert.equal(a.idleReason,"FILTERED_BTC_TOO_FAR_FROM_TARGET");
  assert.equal(a.filter.distanceUsd,96);assert.equal(a.final,true);
  audit._clear();
});

test("classified filtered market audit complete at close (live 1121 23:15)",()=>{
  audit._clear();
  const base={ticker:"KXBTC15M-26DEC312315-15",closeTime:"2027-01-01T04:15:00Z"};
  const row=s=>[s,1000-s,10,90,49100,49105,10,90];
  // Classification partial: verdict + rows down to secLeft 12,
  // exactly where the live CSV stopped with no header.
  audit.record("c",{...base,at:1000,side:"NO",hitAtMs:900,eligible:false,
    idleReason:"FILTERED_BTC_FALLING_60S",
    filter:{ok:false,reason:"BTC_FALLING_60S",distanceUsd:-20},
    final:false,endReason:"RECORDING",
    rows:Array.from({length:139},(_,i)=>row(150-i))},2000);
  // Audit-only continuation to close: remaining rows + final.
  audit.record("c",{...base,at:5000,side:"NO",hitAtMs:900,eligible:false,
    idleReason:"FILTERED_BTC_FALLING_60S",
    filter:{ok:false,reason:"BTC_FALLING_60S",distanceUsd:-20},
    final:true,endReason:"MARKET_CLOSED",
    rows:Array.from({length:151},(_,i)=>row(150-i))},6000);
  const [a]=audit.list("c",0,7000);
  assert.equal(a.final,true);assert.equal(a.endReason,"MARKET_CLOSED");
  assert.equal(a.side,"NO");assert.equal(a.eligible,false);
  assert.equal(a.idleReason,"FILTERED_BTC_FALLING_60S");
  assert.equal(a.rows.length,151);
  assert.equal(a.rows[0][0],150);assert.equal(a.rows[150][0],0);
  audit._clear();
});
