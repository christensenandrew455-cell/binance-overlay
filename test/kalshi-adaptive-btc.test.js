"use strict";
const test=require("node:test"),assert=require("node:assert/strict"),s=require("../lib/kalshi-adaptive-btc");
const close=Date.parse("2026-12-05T00:15:00Z"),at=close-240000;
const q=(bid,ask,t=at,patch={})=>({ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime:new Date(close).toISOString(),observedAt:t,yesBid:bid,yesAsk:ask,...patch});
test("exact 85c both sides, final four minutes, no momentum requirement",()=>{
 for(const [quote,mirror,side] of [[q(8400,8500),false,"YES"],[q(1500,1600),true,"NO"]]){
  assert.deepEqual(s.evidence(quote,quote,s.RULE_ID,mirror),{id:94,mirrored:mirror,side,limitUnits:8500});
  assert.equal(s.evidence(quote,quote,93,mirror),null);
  assert.equal(s.evidence(quote,quote,s.RULE_ID,!mirror),null);
 }
 for(const quote of [q(8400,8500,at-1),q(8400,8500,close),q(8300,8400),q(8500,8600),q(1500,8500),q(8400,8500,at,{ticker:"KXETH15M-TEST"})])
  assert.equal(s.evidence(quote,quote,s.RULE_ID,false),null);
});
