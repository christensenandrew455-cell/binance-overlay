"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const s=require("../lib/kalshi-daily-btc");
const close=Date.parse("2026-12-07T14:15:00Z"),target=close-360000;
const q=(patch={})=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:target,yesBid:5400,yesAsk:5500,...patch});
test("BTC YES checkpoint with inclusive ask range and Eastern hours",()=>{
 assert.equal(s.dailyEvidence(q(),s.RULE_ID,false).limitUnits,5500);
 assert.equal(s.dailyEvidence(q({yesAsk:7400}),s.RULE_ID,false).limitUnits,7400);
 for(const patch of [{yesAsk:5499},{yesAsk:7401},{observedAt:target-1},{observedAt:target+2001},{ticker:"KXETH15M-TEST"},{yesBid:5500}])assert.equal(s.dailyEvidence(q(patch),s.RULE_ID,false),null);
 assert.equal(s.dailyEvidence(q(),s.RULE_ID,true),null);
 const no=q({yesBid:4500,yesAsk:4600});
 assert.deepEqual(s.dailyEvidence(no,s.RULE_ID,true),{id:s.RULE_ID,mirrored:true,side:"NO",limitUnits:5500});
 assert.equal(s.dailyEvidence(q({yesBid:2600,yesAsk:2700}),s.RULE_ID,true).limitUnits,7400);
 assert.equal(s.dailyEvidence(q({yesBid:4501,yesAsk:4600}),s.RULE_ID,true),null);
 assert.equal(s.dailyEvidence(q({yesBid:2599,yesAsk:2700}),s.RULE_ID,true),null);
 assert.equal(s.dailyEvidence(no,s.RULE_ID,false),null);
 const off=Date.parse("2026-12-07T13:00:00Z");
 assert.equal(s.dailyEvidence(q({closeTime:new Date(off).toISOString(),observedAt:off-360000}),s.RULE_ID,false),null);
});
