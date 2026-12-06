"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {FastEntryPreview,readFastRisk,RISK_TTL_MS}=require("../lib/kalshi-fast-entry-preview");
const close=1000000,ticker="KXBTC15M-TEST",other="KXETH15M-TEST";
const closeTime=new Date(close).toISOString();
const claims=[{ticker,closeTime,exchangeIndex:2},{ticker:other,closeTime,exchangeIndex:2}];
function setup({cash=500,shard=500,equity=500,open=false,wager=24,anchor=500}={}){
 let now=close-50000,reads=0;
 const preview=new FastEntryPreview({claims,anchorCents:anchor,wagerCents:wager,now:()=>now,
  readRisk:async()=>{reads++;return {startedAt:now,preparedAt:now,total:{cashCents:cash,equityCents:equity},by:new Map([[2,shard]]),open};}});
 const quote=(seq,ask,side="YES",market=ticker)=>({ticker:market,closeTime,exchangeIndex:2,
  observedAt:now,exchangeAt:now-3,streamId:"stream",streamSeq:seq,
  yesAsk:side==="YES"?ask:10000,yesBid:side==="NO"?10000-ask:0});
 return {preview,quote,now:()=>now,advance:ms=>{now+=ms;},reads:()=>reads};
}
test("server fast path arms and creates the same affordable IOC without any post-trigger read",async()=>{
 for(const side of ["YES","NO"]){
  const f=setup();await f.preview.refresh();
  assert.equal(f.preview.observe(f.quote(1,1000,side)),null);
  f.advance(14);
  const result=f.preview.observe(f.quote(2,2100,side));
  assert.equal(result.reason,"WOULD_SUBMIT");assert.equal(result.side,side);
  assert.equal(result.count,1);assert.equal(result.limitUnits,2200);assert.equal(result.budgetCents,24);
  assert.equal(result.order.price,side==="YES"?"0.2200":"0.7800");
  assert.equal(result.order.time_in_force,"immediate_or_cancel");
  assert.equal(f.reads(),1);assert.equal(result.timing.exchangeToServerMs,3);
  // A simultaneous second coin must not create another candidate.
  assert.equal(f.preview.observe(f.quote(3,1000,side,other)),null);
  assert.equal(f.preview.observe(f.quote(4,2000,side,other)),null);
  f.preview.stop();
 }
});
test("unfunded, open positions, drawdown, and stale risk never produce an order",async()=>{
 for(const [options,reason] of [[{shard:20},"PATTERN_FUNDING_REQUIRED"],[{open:true},"OPEN_POSITION_EXISTS"],
 [{equity:200,cash:200,shard:200},"PATTERN_DRAWDOWN_LOCK"],[{wager:21},"PATTERN_BUDGET_UNAVAILABLE"]]){
  const f=setup(options);await f.preview.refresh();
  f.preview.observe(f.quote(1,1000));
  const result=f.preview.observe(f.quote(2,2100));
  assert.equal(result.reason,reason);assert.equal(result.order,undefined);
 }
 const f=setup();await f.preview.refresh();f.preview.observe(f.quote(1,1000));f.advance(RISK_TTL_MS+1);
 const result=f.preview.observe(f.quote(2,2100));assert.equal(result.reason,"FAST_RISK_NOT_READY");assert.equal(result.order,undefined);
});
test("old prices, missing anchors, disconnect, and close cannot trigger",async()=>{
 const f=setup();await f.preview.refresh();f.preview.observe(f.quote(1,1000));
 const stale=f.quote(2,2100);f.advance(251);assert.equal(f.preview.observe(stale),null);
 assert.equal(f.preview.observe(f.quote(3,2100)),null);
 f.preview.observe(f.quote(4,1000));f.preview.invalidate(ticker);
 assert.equal(f.preview.observe(f.quote(5,2100)),null);
 f.preview.observe(f.quote(6,1000));f.preview.stop();
 assert.equal(f.preview.observe(f.quote(7,2100)),null);
 const g=setup();await g.preview.refresh();g.preview.observe(g.quote(1,1000));g.advance(50000);
 assert.equal(g.preview.observe(g.quote(2,2100)),null);
});
test("risk preparation uses one total read and only GETs, concurrently",async()=>{
 let release;const paths=[];
 const promise=readFastRisk({now:()=>12345,readTotal:()=>new Promise(r=>{release=r;}),
  kalshi:async(method,path)=>{assert.equal(method,"GET");paths.push(path);
   if(path==="/portfolio/subaccounts/balances")return {subaccount_balances:[{subaccount_number:0,exchange_index:2,balance:"5.0000"}]};
   return {market_positions:[],cursor:""};
  }});
 assert.equal(paths.length,2);release({cashCents:500,equityCents:500});
 const risk=await promise;assert.equal(risk.by.get(2),500);assert.equal(risk.open,false);
});
test("risk refresh failure invalidates previously prepared risk",async()=>{
 const f=setup();await f.preview.refresh();f.preview.observe(f.quote(1,1000));
 f.preview.readRisk=async()=>{throw Error("unavailable");};await f.preview.refresh();
 assert.equal(f.preview.observe(f.quote(2,2100)).reason,"FAST_RISK_NOT_READY");
});
