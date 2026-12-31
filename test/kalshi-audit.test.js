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
