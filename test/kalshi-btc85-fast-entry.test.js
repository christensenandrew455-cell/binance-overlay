"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {prepareFastBtc,FastBtcEntry}=require("../lib/kalshi-btc85-fast-entry");
const close=1000000,ticker="KXBTC15M-TEST",claim={ticker,closeTime:new Date(close).toISOString(),exchangeIndex:2};
function setup(){
 let at=close-240000;const calls=[];
 const permit=prepareFastBtc({funds:{exchangeIndex:2,equityCents:2000,cashCents:2000,exchangeCashCents:2000},anchorCents:2000,wagerCents:100,open:false,now:at});
 const fast=new FastBtcEntry({claim,permit,now:()=>at,kalshi:async(method,path,body)=>{
   calls.push({method,path,body});
   return {order_id:"test-order",client_order_id:body.client_order_id,fill_count:"1.00",remaining_count:"0.00"};
 }});
 const q=(yesBid,yesAsk,age=0)=>({...claim,yesBid,yesAsk,observedAt:at,exchangeAt:at-age});
 return {fast,calls,q,setAt:v=>{at=v;}};
}
test("BTC85 server hot path sends exactly one POST and no GET for each side",async()=>{
 for(const side of ["YES","NO"]){
  const f=setup();
  assert.equal(f.fast.observe(f.q(1400,8600)),null);
  const a=f.fast.observe(side==="YES"?f.q(8400,8500):f.q(1500,1600));
  assert.equal(a.rule.side,side);
  const result=await f.fast.submit(a);
  assert.equal(f.calls.length,1);assert.equal(f.calls[0].method,"POST");
  assert.equal(f.calls[0].body.price,side==="YES"?"0.8500":"0.1500");
  assert.equal(result.receipt.filled,"1.00");
  assert.equal(f.fast.observe(f.q(8400,8500)),null);
 }
});
test("out-of-window, stale, 84c, 86c and expired market never fire",()=>{
 const f=setup();f.setAt(close-240001);
 assert.equal(f.fast.observe(f.q(8400,8500)),null);
 f.setAt(close-1000);
 assert.equal(f.fast.observe(f.q(8400,8500,251)),null);
 assert.equal(f.fast.observe(f.q(8300,8400)),null);
 assert.equal(f.fast.observe(f.q(8500,8600)),null);
 f.setAt(close);assert.equal(f.fast.observe(f.q(8400,8500)),null);
 assert.equal(f.calls.length,0);
});
test("arm cannot bypass open position or balance cap",()=>{
 assert.throws(()=>prepareFastBtc({funds:{exchangeIndex:2,equityCents:2000,cashCents:2000,exchangeCashCents:2000},anchorCents:2000,wagerCents:100,open:true}),/OPEN_POSITION_EXISTS/);
 assert.throws(()=>prepareFastBtc({funds:{exchangeIndex:2,equityCents:1200,cashCents:1200,exchangeCashCents:1200},anchorCents:2000,wagerCents:100,open:false}),/PATTERN_BUDGET_UNAVAILABLE/);
});

test("warmup permits clock skew but the four-minute trigger remains exact",()=>{
 const {armWindow}=require("../lib/kalshi-btc85-fast-entry");
 assert.equal(armWindow(close,close-255000),true);
 assert.equal(armWindow(close,close-270001),false);
 const f=setup();f.setAt(close-240001);assert.equal(f.fast.observe(f.q(8400,8500)),null);
 f.setAt(close-240000);assert.equal(f.fast.observe(f.q(8400,8500)).rule.side,"YES");
});

test("7 percent of selected balance, limited by actual cash, existing count cap and account equity",()=>{
 const funds={exchangeIndex:2,equityCents:8000,cashCents:8000,exchangeCashCents:8000};
 const p=prepareFastBtc({funds,anchorCents:8000,wagerCents:560,open:false});
 assert.equal(p.budgetCents,560);assert.equal(p.count,6);
 const q=prepareFastBtc({funds,anchorCents:8000,wagerCents:99999,open:false});
 assert.equal(q.budgetCents,560);
 const r=prepareFastBtc({funds:{...funds,exchangeCashCents:250},anchorCents:8000,wagerCents:560,open:false});
 assert.equal(r.budgetCents,250);assert.equal(r.count,2);
 const big=prepareFastBtc({funds:{...funds,equityCents:1000000,cashCents:1000000,exchangeCashCents:1000000},anchorCents:1000000,wagerCents:70000,open:false});
 assert.equal(big.count,100);assert.equal(big.budgetCents,8700);
 assert.throws(()=>new FastBtcEntry({claim,permit:{...p,budgetCents:561},kalshi:()=>{}}),/FAST_ARM_INVALID/);
});
