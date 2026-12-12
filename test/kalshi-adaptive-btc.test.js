"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const s=require("../lib/kalshi-adaptive-btc");
const close=Date.parse("2026-12-05T00:15:00Z"),at=close-120000;
const q=(bid,ask,t=at,patch={})=>({ticker:"KXBTC15M-TEST",exchangeIndex:0,closeTime:new Date(close).toISOString(),observedAt:t,yesBid:bid,yesAsk:ask,...patch});
test("buy opposite of declining original at exactly 70c in final 3 minutes",()=>{
 const prior=q(8100,8300,at-180000),entry=q(6900,7100);
 assert.deepEqual(s.evidence(prior,entry,s.RULE_ID,true),{id:93,mirrored:true,side:"NO",limitUnits:3100});
 assert.deepEqual(s.evidence(q(1700,1900,at-180000),q(2900,3100),s.RULE_ID,false),{id:93,mirrored:false,side:"YES",limitUnits:3100});
 assert.equal(s.evidence(prior,entry,s.RULE_ID,false),null);
 assert.equal(s.evidence(q(7200,7400,at-180000),entry,s.RULE_ID,true),null);
 assert.equal(s.evidence(q(8100,8300,at-179999),entry,s.RULE_ID,true),null);
 assert.equal(s.evidence(q(8100,8300,at-190001),entry,s.RULE_ID,true),null);
 assert.equal(s.evidence(prior,q(6900,7100,at,{exchangeIndex:1}),s.RULE_ID,true),null);
 assert.equal(s.evidence(prior,q(6800,6900),s.RULE_ID,true),null);
 for(const [b,a] of [[6800,7000],[6900,7300],[6900,7000],[7000,7100]])assert.equal(s.evidence(prior,q(b,a),s.RULE_ID,true),null);
 assert.equal(s.evidence(prior,q(0,7100),s.RULE_ID,true),null);
});
