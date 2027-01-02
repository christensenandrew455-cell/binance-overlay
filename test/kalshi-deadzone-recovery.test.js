"use strict";
const test=require("node:test"),a=require("node:assert/strict");
const {recoverDeadZone,stableId}=require("../lib/kalshi-deadzone-recovery");
const ticker="KXBTC15M-TEST",close=Date.parse("2026-12-05T00:15:00Z"),now=close+180000;
const iso=ms=>new Date(ms).toISOString();
function order(kind,n,{id,qty,limit,side="YES",status="executed",client}={}){
 const buy=kind==="entry";
 return {order_id:id,client_order_id:client||stableId(`deadzone-${kind}:${ticker}:${n}`),
  ticker,exchange_index:0,subaccount_number:0,status,
  book_side:buy===(side==="YES")?"bid":"ask",
  yes_price_dollars:limit,initial_count_fp:qty,fill_count_fp:qty,remaining_count_fp:"0.00"};
}
function fill(id,orderId,{qty,price,fee="0.020000",side="YES",buy=true}={}){
 return {fill_id:id,order_id:orderId,ticker,exchange_index:0,subaccount_number:0,
  book_side:buy===(side==="YES")?"bid":"ask",count_fp:qty,
  yes_price_dollars:price,fee_cost:fee};
}
function fake({orders=[],fills=[],settlements=[],result="yes",paginateOrders=false}={}){
 return async(method,path)=>{
  a.equal(method,"GET");
  if(path.startsWith("/markets/"))return {market:{ticker,status:"settled",result,
   close_time:iso(close),exchange_index:0,settlement_ts:iso(close+60000)}};
  if(path.startsWith("/portfolio/orders?")){
   if(paginateOrders&&!path.includes("cursor="))return {orders:orders.slice(0,1),cursor:"p2"};
   if(paginateOrders)return {orders:orders.slice(1),cursor:""};
   return {orders,cursor:""};
  }
  if(path.startsWith("/portfolio/fills?"))return {fills,cursor:""};
  if(path.startsWith("/portfolio/settlements?"))return {settlements,cursor:""};
  throw Error("unexpected route "+path);
 };
}
const settlement=(revenue,fee,result="yes")=>({ticker,exchange_index:0,market_result:result,
 revenue_dollars:revenue,fee_cost:fee,settled_time:iso(close+90000)});

test("multi-cycle buy/sell/buy held to win aggregates every cycle once",async()=>{
 const orders=[
  order("entry",1,{id:"buy-00000001",qty:"2.00",limit:"0.4200"}),
  order("exit",1,{id:"sell-0000001",qty:"2.00",limit:"0.3900"}),
  order("entry",2,{id:"buy-00000002",qty:"2.00",limit:"0.4700"})];
 const fills=[
  fill("f1","buy-00000001",{qty:"2.00",price:"0.4000"}),
  fill("f2","sell-0000001",{qty:"2.00",price:"0.4000",buy:false}),
  fill("f3","buy-00000002",{qty:"2.00",price:"0.4500"})];
 const r=await recoverDeadZone(fake({orders,fills,settlements:[settlement("2.000000","0.060000")]}),
  {ticker,orderId:"buy-00000002",side:"YES"},now);
 a.equal(r.quantity,"4.00");a.equal(r.exitQuantity,"2.00");
 a.equal(r.notionalMicros,1700000);a.equal(r.feeMicros,60000);
 a.equal(r.saleMicros,800000);a.equal(r.settlementMicros,2000000);
 a.equal(r.revenueMicros,2800000);a.equal(r.settledAt,close+90000);
});

test("flat after sell with no settlement record settles on sale proceeds",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"2.00",limit:"0.4200"}),
  order("exit",1,{id:"sell-0000001",qty:"2.00",limit:"0.3900"})];
 const fills=[fill("f1","buy-00000001",{qty:"2.00",price:"0.4000"}),
  fill("f2","sell-0000001",{qty:"2.00",price:"0.4000",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"no"}),
  {ticker,orderId:"buy-00000001",side:"YES"},now);
 a.equal(r.revenueMicros,800000);a.equal(r.settlementMicros,0);
 a.equal(r.settledAt,close+60000);
});

test("partial sell plus held remainder losing at settlement",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"4.00",limit:"0.4200"}),
  order("exit",1,{id:"sell-0000001",qty:"1.00",limit:"0.3400"})];
 const fills=[fill("f1","buy-00000001",{qty:"4.00",price:"0.4000",fee:"0.040000"}),
  fill("f2","sell-0000001",{qty:"1.00",price:"0.3500",fee:"0.010000",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"no",
  settlements:[settlement("0.000000","0.050000","no")]}),
  {ticker,orderId:"buy-00000001",side:"YES"},now);
 a.equal(r.quantity,"4.00");a.equal(r.exitQuantity,"1.00");
 a.equal(r.notionalMicros,1600000);a.equal(r.saleMicros,350000);
 a.equal(r.settlementMicros,0);a.equal(r.feeMicros,50000);
});

test("no-fill rebuy order and pagination do not change the aggregate",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"2.00",limit:"0.4200"}),
  order("exit",1,{id:"sell-0000001",qty:"2.00",limit:"0.3900"}),
  {...order("entry",2,{id:"buy-00000002",qty:"0.00",limit:"0.4700",status:"canceled"}),
   initial_count_fp:"2.00"}];
 const fills=[fill("f1","buy-00000001",{qty:"2.00",price:"0.4000"}),
  fill("f2","sell-0000001",{qty:"2.00",price:"0.4000",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"no",paginateOrders:true}),
  {ticker,orderId:"buy-00000001",side:"YES"},now);
 a.equal(r.quantity,"2.00");a.equal(r.revenueMicros,800000);
});

test("NO side buy/sell aggregates with inverted yes prices",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"2.00",limit:"0.5800",side:"NO"}),
  order("exit",1,{id:"sell-0000001",qty:"2.00",limit:"0.6100",side:"NO"})];
 const fills=[fill("f1","buy-00000001",{qty:"2.00",price:"0.6000",side:"NO"}),
  fill("f2","sell-0000001",{qty:"2.00",price:"0.6000",side:"NO",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"yes"}),
  {ticker,orderId:"buy-00000001",side:"NO"},now);
 a.equal(r.notionalMicros,800000);a.equal(r.saleMicros,800000);
});

test("external filled order, buy above 99, duplicate fill, fee mismatch all refuse",async()=>{
 const buy=order("entry",1,{id:"buy-00000001",qty:"2.00",limit:"0.4200"});
 const buyFill=fill("f1","buy-00000001",{qty:"2.00",price:"0.4000"});
 const ext={...order("entry",9,{id:"ext-00000001",qty:"1.00",limit:"0.4200"}),client_order_id:"manual-order"};
 await a.rejects(recoverDeadZone(fake({orders:[buy,ext],fills:[buyFill]}),
  {ticker,orderId:"buy-00000001",side:"YES"},now),/DEADZONE_EXTERNAL_ORDER/);
 const buy99=order("entry",2,{id:"buy-00000002",qty:"2.00",limit:"0.9950"});
 await a.rejects(recoverDeadZone(fake({orders:[buy,buy99],
  fills:[buyFill,fill("f2","buy-00000002",{qty:"2.00",price:"0.9950"})]}),
  {ticker,orderId:"buy-00000001",side:"YES"},now),/DEADZONE_ORDER_LIMIT_MISMATCH/);
 await a.rejects(recoverDeadZone(fake({orders:[buy],
  fills:[fill("f1","buy-00000001",{qty:"1.00",price:"0.4000"}),
         fill("f1","buy-00000001",{qty:"1.00",price:"0.4000"})],
  settlements:[settlement("2.000000","0.020000")]}),
  {ticker,orderId:"buy-00000001",side:"YES"},now),/DEADZONE_FILL_IDENTITY_MISMATCH/);
 await a.rejects(recoverDeadZone(fake({orders:[buy],fills:[buyFill],
  settlements:[settlement("2.000000","0.990000")]}),
  {ticker,orderId:"buy-00000001",side:"YES"},now),/DEADZONE_SETTLEMENT_MISMATCH/);
});

test("schema-invalid order fields are a 409 mismatch, not a bare 500 code",async()=>{
 const bad={...order("entry",1,{id:"buy-00000001",qty:"2.00",limit:"0.4200"}),
  remaining_count_fp:null};
 await a.rejects(recoverDeadZone(fake({orders:[bad],fills:[]}),
  {ticker,orderId:"buy-00000001",side:"YES"},now),
  e=>e.message==="DEADZONE_ORDER_HISTORY_MISMATCH"&&e.status===409);
});

test("server fast-exit sell is own order, not external (live 17:00 wedge)",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"1.00",limit:"0.4200"}),
  order("exit",1,{id:"sell-0000001",qty:"1.00",limit:"0.3700",
   client:stableId(`deadzone-fast-exit:${ticker}:1:1`)})];
 const fills=[fill("f1","buy-00000001",{qty:"1.00",price:"0.4000"}),
  fill("f2","sell-0000001",{qty:"1.00",price:"0.4000",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"no"}),
  {ticker,orderId:"buy-00000001",side:"YES"},now);
 a.equal(r.exitQuantity,"1.00");a.equal(r.saleMicros,400000);a.equal(r.settlementMicros,0);
});

test("fast-exit attempt 21+ is own order (audit 2026-12-19)",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"1.00",limit:"0.4200"}),
  order("exit",1,{id:"sell-0000001",qty:"1.00",limit:"0.3700",
   client:stableId(`deadzone-fast-exit:${ticker}:1:21`)})];
 const fills=[fill("f1","buy-00000001",{qty:"1.00",price:"0.4000"}),
  fill("f2","sell-0000001",{qty:"1.00",price:"0.4000",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"no"}),
  {ticker,orderId:"buy-00000001",side:"YES"},now);
 a.equal(r.exitQuantity,"1.00");
});

test("buyback 95c no-limit and trail sell settle; buy above 99c refuses",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"1.00",limit:"0.9900"}),
  order("exit",1,{id:"sell-0000001",qty:"1.00",limit:"0.9300",
   client:stableId(`deadzone-fast-exit:${ticker}:1:1`)})];
 const fills=[fill("f1","buy-00000001",{qty:"1.00",price:"0.9500"}),
  fill("f2","sell-0000001",{qty:"1.00",price:"0.9380",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"yes"}),
  {ticker,orderId:"buy-00000001",side:"YES"},now);
 a.equal(r.exitQuantity,"1.00");
 const bad=[order("entry",1,{id:"buy-00000001",qty:"1.00",limit:"0.9950"})];
 await a.rejects(recoverDeadZone(fake({orders:bad,fills:[fill("f9","buy-00000001",{qty:"1.00",price:"0.9950"})],result:"yes"}),
  {ticker,orderId:"buy-00000001",side:"YES"},now),/DEADZONE_ORDER_LIMIT_MISMATCH/);
});


test("193-contract full-mode buy and sell settle (live 2027-01-01)",async()=>{
 const orders=[order("entry",1,{id:"buy-00000001",qty:"193.00",limit:"0.9900"}),
  order("exit",1,{id:"sell-0000001",qty:"193.00",limit:"0.0100",
   client:stableId(`deadzone-fast-exit:${ticker}:1:1`)})];
 const fills=[fill("f1","buy-00000001",{qty:"193.00",price:"0.1100",fee:"1.322700"}),
  fill("f2","sell-0000001",{qty:"193.00",price:"0.0720",fee:"0.902800",buy:false})];
 const r=await recoverDeadZone(fake({orders,fills,result:"no"}),
  {ticker,orderId:"buy-00000001",side:"YES"},now);
 a.equal(r.quantity,"193.00");a.equal(r.exitQuantity,"193.00");
 a.equal(r.notionalMicros,21230000);a.equal(r.saleMicros,13896000);
});
