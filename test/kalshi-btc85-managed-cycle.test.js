"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {ManagedBtcCycle,recoverManagedCycle,id}=require("../lib/kalshi-btc85-managed-cycle");
const close=1000000,ticker="KXBTC15M-TEST",claim={ticker,closeTime:new Date(close).toISOString(),exchangeIndex:2};
function setup(side="YES"){
 let at=close-240000,fill="1.00",uncertain=false;
 const writes=[],permit={count:1,budgetCents:100,cashCents:2000,exchangeCashCents:200,expiresAt:close+10000};
 const cycle=new ManagedBtcCycle({claim,permit,now:()=>at,kalshi:async(method,path,body)=>{
   assert.equal(method,"POST");assert.equal(path,"/portfolio/events/orders");writes.push(body);
   if(uncertain)throw Error("UNKNOWN_WRITE");
   return {order_id:"order-"+writes.length,client_order_id:body.client_order_id,fill_count:fill,remaining_count:"0.00"};
 }});
 const quote=(yesBid,yesAsk,age=0)=>({...claim,yesBid,yesAsk,observedAt:at,exchangeAt:at-age});
 const enter=()=>cycle.acceptInitial({order:{ticker},rule:{side},receipt:{filled:"1.00"}});
 return {cycle,quote,enter,writes,setAt:t=>{at=t;},setFill:q=>{fill=q;},unknown:()=>{uncertain=true;}};
}
test("both sides: timed reduce-only sale, full confirmation, one opposite 80c purchase",async()=>{
 for(const side of ["YES","NO"]){
  const f=setup(side);f.enter();
  const stopQuote=()=>side==="YES"?f.quote(5000,5100):f.quote(4900,5000);
  f.setAt(close-45001);assert.equal(f.cycle.observe(stopQuote()),null);
  f.setAt(close-45000);const a=f.cycle.observe(stopQuote());
  assert.equal(a.kind,"STOP");assert.equal(a.side,side);assert.equal(a.order.reduce_only,true);
  assert.equal(a.order.price,side==="YES"?"0.4900":"0.5100");
  await f.cycle.submit(a);f.setAt(close-44999);
  const flip=f.cycle.observe(side==="YES"?f.quote(2000,2100):f.quote(7900,8000));
  assert.equal(flip.kind,"REENTRY");assert.equal(flip.side,side==="YES"?"NO":"YES");
  assert.equal(flip.order.reduce_only,false);assert.equal(flip.order.price,side==="YES"?"0.2000":"0.8000");
  await f.cycle.submit(flip);assert.equal(f.cycle.observe(stopQuote()),null);assert.equal(f.writes.length,2);
 }
});
test("hold above 50, skip stale checkpoint and late entry",()=>{
 const f=setup();f.enter();f.setAt(close-45000);
 assert.equal(f.cycle.observe(f.quote(5100,5200)).notice.stage,"CHECKPOINT_HOLD");
 f.setAt(close-44000);assert.equal(f.cycle.observe(f.quote(2000,2100)),null);
 const g=setup();g.enter();g.setAt(close-45000);assert.equal(g.cycle.observe(g.quote(4000,4100,251)),null);
 g.setAt(close-43999);assert.equal(g.cycle.expireCheckpoint().stage,"CHECKPOINT_MISSING");
 const h=setup();h.setAt(close-44000);h.enter();assert.equal(h.cycle.phase,"HOLD_LATE_ENTRY");
});
test("unfilled, partial or uncertain stop cannot reverse",async()=>{
 for(const fill of ["0.00","0.50"]){
  const f=setup();f.enter();f.setAt(close-45000);f.setFill(fill);
  await f.cycle.submit(f.cycle.observe(f.quote(4000,4100)));
  f.setAt(close-44000);assert.equal(f.cycle.observe(f.quote(2000,2100)),null);assert.equal(f.writes.length,1);
 }
 const f=setup();f.enter();f.setAt(close-45000);f.unknown();
 await assert.rejects(f.cycle.submit(f.cycle.observe(f.quote(4000,4100))),/UNKNOWN_WRITE/);
 f.setAt(close-44000);assert.equal(f.cycle.observe(f.quote(2000,2100)),null);
});
function historical({partial=false,flat=false,external=false}={}){
 const make=(kind,oid,book,price,count,at)=>({ticker,exchange_index:2,subaccount_number:0,order_id:oid,
  client_order_id:id(kind,ticker),book_side:book,yes_price_dollars:price,fill_count_fp:count,
  initial_count_fp:"1.00",remaining_count_fp:"0.00",status:"executed",created_time:new Date(at).toISOString()});
 const orders=[make("pattern-entry","entry-order","bid","0.8500","1.00",close-200000),
  make("managed-stop","stop-order","ask","0.4900",partial?"0.50":"1.00",close-45000)];
 if(!partial&&!flat)orders.push(make("managed-reentry","flip-order","ask","0.2000","1.00",close-20000));
 const rows=orders.map((o,i)=>({fill_id:"fill-"+i,order_id:o.order_id,ticker,exchange_index:2,subaccount_number:0,
  book_side:o.book_side,count_fp:o.fill_count_fp,yes_price_dollars:o.yes_price_dollars,fee_cost:i===0?"0.0100":"0.0200"}));
 if(external)rows.push({...rows[0],fill_id:"external",order_id:"other"});
 const settlements=flat?[]:[{ticker,exchange_index:2,market_result:"no",revenue_dollars:partial?"0.0000":"1.0000",
  fee_cost:"0.0100",settled_time:new Date(close+2000).toISOString()}];
 return async(method,path)=>{
  assert.equal(method,"GET");
  if(path.startsWith("/markets/"))return {market:{ticker,exchange_index:2,status:"settled",result:"no",close_time:claim.closeTime}};
  if(path.startsWith("/portfolio/orders?"))return {orders,cursor:""};
  if(path.startsWith("/portfolio/fills?"))return {fills:rows,cursor:""};
  if(path.startsWith("/portfolio/settlements?"))return {settlements,cursor:""};
  throw Error("unexpected read");
 };
}
test("recovery accounts all legs, actual fees and proceeds",async()=>{
 const r=await recoverManagedCycle(historical(),{ticker,orderId:"entry-order",side:"YES"},close+70000);
 assert.equal(r.notionalMicros,1650000);assert.equal(r.saleMicros,490000);assert.equal(r.settlementMicros,1000000);
 assert.equal(r.feeMicros,50000);assert.equal(r.revenueMicros-r.notionalMicros-r.feeMicros,-210000);
});
test("partial sale, fully flat sale without settlement, and unrelated fill",async()=>{
 const args={ticker,orderId:"entry-order",side:"YES"};
 const p=await recoverManagedCycle(historical({partial:true}),args,close+70000);
 assert.equal(p.exitQuantity,"0.50");assert.equal(p.reentryQuantity,"0.00");assert.equal(p.saleMicros,245000);
 const flat=await recoverManagedCycle(historical({flat:true}),args,close+70000);
 assert.equal(flat.settlementMicros,0);assert.equal(flat.saleMicros,490000);
 await assert.rejects(recoverManagedCycle(historical({external:true}),args,close+70000),/MANAGED_EXTERNAL_FILL/);
});

test("managed funding reserves shard cash before entry, no extra initial stake",()=>{
 const {planFunding}=require("../lib/kalshi-pattern-funding");
 const total={equityCents:2000,cashCents:2000},balances={subaccount_balances:[
  {subaccount_number:0,exchange_index:0,balance:"19.0000"},{subaccount_number:0,exchange_index:2,balance:"1.0000"}]};
 const args={total,balances,destination:2,anchor:2000,wager:100,manual:true};
 assert.equal(planFunding(args).state,"ready");
 const p=planFunding({...args,managed:true});assert.equal(p.state,"transfer");assert.equal(p.plan.amountCents,100);assert.equal(p.plan.managed,true);
});

test("no reentry after a missing bid; a stale submission cannot send an order",async()=>{
 const f=setup();f.enter();f.setAt(close-45000);
 assert.equal(f.cycle.observe(f.quote(0,100)).notice.stage,"STOP_NO_EXECUTABLE_BID");
 const g=setup();g.enter();g.setAt(close-45000);
 const a=g.cycle.observe(g.quote(5000,5100));g.setAt(close-44749);
 assert.equal((await g.cycle.submit(a)).stage,"STALE_BEFORE_SUBMIT");
 assert.equal(g.writes.length,0);
});
test("settlement history cannot finalize a cycle immediately after market close",async()=>{
 await assert.rejects(recoverManagedCycle(historical(),{ticker,orderId:"entry-order",side:"YES"},close+59999),/MANAGED_SETTLEMENT_HISTORY_WAIT/);
});
