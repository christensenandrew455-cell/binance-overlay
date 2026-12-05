"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {directEvidence}=require("../lib/kalshi-60-live");
const {conservativeBudget}=require("../lib/kalshi-pattern-execution");
const {budgetFor}=require("../lib/kalshi-pattern-funding");
const close=Date.parse("2026-12-05T00:15:00Z");
const q=(left,yesBid,yesAsk)=>({ticker:"KXBTC15M-TEST",closeTime:new Date(close).toISOString(),exchangeIndex:0,observedAt:close-left,yesBid,yesAsk});
test("59–61 cent YES and NO, exact final three minutes",()=>{
 assert.equal(directEvidence(q(180000,5900,6000),60,false).side,"YES");
 assert.equal(directEvidence(q(1,4000,4100),60,true).side,"NO");
 assert.equal(directEvidence(q(180001,5900,6000),60,false),null);
 assert.equal(directEvidence(q(0,5900,6000),60,false),null);
 assert.equal(directEvidence(q(1,5900,6100),60,false).limitUnits,6100);
 assert.equal(directEvidence(q(1,5800,5900),60,false).limitUnits,5900);
 assert.equal(directEvidence(q(1,3900,4000),60,true).limitUnits,6100);
 assert.equal(directEvidence(q(1,4100,4200),60,true).limitUnits,5900);
 assert.equal(directEvidence(q(1,5700,5899),60,false),null);
 assert.equal(directEvidence(q(1,6100,6101),60,false),null);
 assert.equal(directEvidence({...q(1,5900,6000),ticker:"KXETH15M-TEST"},60,false),null);
});
test("manual stake supports small balances and respects real funds",()=>{
 const funds={equityCents:5000,cashCents:5000,exchangeCashCents:5000};
 assert.equal(budgetFor(funds,5000,1500,true),1500);
 assert.equal(conservativeBudget({...funds,anchorCents:5000,wagerCents:1500,openExposureCents:0,limitUnits:6000,manual:true}).maxCount,21);
 assert.equal(budgetFor(funds,10000,1500,true),0);
});
