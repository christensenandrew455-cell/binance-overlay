"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const m=require("../lib/kalshi-btc-momentum");
const close=Date.parse("2026-11-27T01:30:00Z"),target=close-420000;
const q={ticker:"KXBTC15M-CURRENT",closeTime:new Date(close).toISOString(),exchangeIndex:0,
 observedAt:target+1300,yesBid:2100,yesAsk:2300,momentum:{target,current:2200,prior:3900,previous:8700,
 previousTicker:"KXBTC15M-PREVIOUS",previousCloseTime:new Date(close-900000).toISOString()}};
test("matches both sides and exact price cap",()=>{
 assert.equal(m.momentumEvidence(q,93,false).capUnits,2300);
 assert.equal(m.momentumEvidence({...q,yesBid:7700,yesAsk:7900,momentum:{...q.momentum,current:7800,prior:6100,previous:1300}},93,true).side,"NO");
 assert.equal(m.momentumEvidence({...q,yesAsk:2400},93,false),null);
 assert.equal(m.momentumEvidence(q,93,true),null);
});
test("rejects missing history, unrelated market, wrong time, insufficient declines",()=>{
 for(const patch of [{previous:null},{previousTicker:q.ticker},{previousCloseTime:q.closeTime},{prior:3199},{target:target-240000}])
  assert.equal(m.momentumEvidence({...q,momentum:{...q.momentum,...patch}},93,false),null);
 assert.equal(m.momentumEvidence({...q,observedAt:target+6001},93,false),null);
});
test("selects final trade in exact second, not future prints or missing/ambiguous data",()=>{
 const row=(offset,price)=>({ticker:q.ticker,created_time:new Date(target+offset).toISOString(),yes_price_dollars:price});
 const page={cursor:"",trades:[row(1000,"0.9900"),row(100,"0.2100"),row(900,"0.2200")]};
 assert.equal(m.secondClose(page,q.ticker,target),2200);
 assert.equal(m.secondClose({...page,cursor:"more"},q.ticker,target),null);
 assert.equal(m.secondClose({cursor:"",trades:[row(1000,"0.99")]},q.ticker,target),null);
 assert.equal(m.secondClose({...page,trades:[...page.trades,row(900,"0.23")]},q.ticker,target),null);
});
test("matches exact 10-cent boundary and rejects invalid range",()=>{
 assert.deepEqual(m.matchPrices(2000,3000,3000),{side:"YES",signalUnits:2000});
 assert.equal(m.matchPrices(1999,3000,3000),null);
 assert.equal(m.matchPrices(4000,5000,5000),null);
 assert.equal(m.matchPrices(2200,3199,8700),null);
});
