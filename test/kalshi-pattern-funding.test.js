"use strict";
const test=require("node:test");
const assert=require("node:assert/strict");
const {planFunding,transferPayload,submitFunding,fundingStatus}=require("../lib/kalshi-pattern-funding");
const id="7f362df5-d32b-4502-b831-4023f78760ab";
const total={cashCents:16484,equityCents:16484};
const balances={subaccount_balances:[
 {subaccount_number:0,exchange_index:0,balance:"156.8000"},
 {subaccount_number:0,exchange_index:2,balance:"8.0400"},
 {subaccount_number:4,exchange_index:0,balance:"900.0000"}
]};
const input={total,balances,destination:2,anchor:16484,wager:4900,now:1000,clientId:id};
test("reproduce reported $8.04 shard balance and fund only the $49 budget shortfall",()=>{
 const p=planFunding(input);
 assert.equal(p.state,"transfer");assert.equal(p.budgetCents,4900);assert.equal(p.localCents,804);
 assert.equal(p.plan.amountCents,4096);
 assert.deepEqual(transferPayload(p.plan),{
  source:"event_contract",destination:"event_contract",amount:409600,
  client_transfer_id:id,source_exchange_shard:0,destination_exchange_shard:2,
  source_subaccount:0,destination_subaccount:0});
});
test("ready when funded; never move other subaccounts' money or exceed existing caps",()=>{
 const funded={subaccount_balances:[{subaccount_number:0,exchange_index:0,balance:"115.8400"},
 {subaccount_number:0,exchange_index:2,balance:"49.0000"}]};
 assert.equal(planFunding({...input,balances:funded}).state,"ready");
 assert.equal(planFunding({...input,anchor:40000}).state,"unavailable");
 assert.equal(planFunding({...input,wager:999999}).budgetCents,4945);
 assert.throws(()=>planFunding({...input,total:{cashCents:17000,equityCents:17000}}),/FUNDING_BALANCE_SNAPSHOT_MISMATCH/);
 assert.throws(()=>planFunding({...input,balances:{subaccount_balances:[{subaccount_number:4,exchange_index:0,balance:"164.8400"}]}}),/FUNDING_PRIMARY_ACCOUNT_UNAVAILABLE/);
});
test("transfer submit rechecks available cash before the one write",async()=>{
 const p=planFunding(input).plan;let writes=0;
 const kalshi=async(method,path,payload)=>{
  if(method==="GET"){assert.equal(path,"/portfolio/subaccounts/balances");return balances;}
  writes++;assert.equal(payload.amount,409600);return {transfer_id:"transfer-1"};
 };
 assert.deepEqual(await submitFunding({kalshi,readTotal:async()=>total,plan:p,now:()=>2000}),{transferId:"transfer-1"});
 assert.equal(writes,1);
 await assert.rejects(submitFunding({kalshi,readTotal:async()=>total,plan:p,now:()=>62000}),/FUNDING_PLAN_STALE/);
 assert.equal(writes,1);
});
test("unknown transfer does not count as funded; history is read only",async()=>{
 const get=async(method,path)=>{assert.equal(method,"GET");assert.match(path,/intra_exchange_instance_transfers/);return {transfers:[]};};
 assert.deepEqual(await fundingStatus(get,id),{state:"unknown",clientId:id});
 const complete=async(method)=>{assert.equal(method,"GET");return {transfers:[{
  client_transfer_id:id,transfer_id:"transfer-1",source:"event_contract",destination:"event_contract",
  source_exchange_shard:0,destination_exchange_shard:2,status:"complete",amount:"40.9600"}]}};
 assert.equal((await fundingStatus(complete,id)).amountCents,4096);
});

test("total account balance remains distinct from the trade budget and shard cash",()=>{
 const p=planFunding({...input,total:{equityCents:13240,cashCents:13240},
 balances:{subaccount_balances:[{subaccount_number:0,exchange_index:0,balance:"92.6800"},{subaccount_number:0,exchange_index:2,balance:"39.7200"}]}});
 assert.equal(p.state,"ready");assert.equal(p.equityCents,13240);
 assert.equal(p.cashCents,13240);assert.equal(p.budgetCents,3972);assert.equal(p.localCents,3972);
});

 test("manual funding uses the chosen stake, bounded by actual cash",()=>{
 assert.equal(planFunding({...input,wager:30,manual:true}).budgetCents,30);
 assert.equal(planFunding({...input,wager:9000,manual:true}).budgetCents,9000);
 assert.equal(planFunding({...input,wager:999999,manual:true}).budgetCents,total.cashCents);
 });

test("fast entry checks total and primary shard balances concurrently without a second balance request",async()=>{
 const {readMarketFunds}=require("../lib/kalshi-pattern-funding");
 let release,started=false,reads=0;
 const readTotal=()=>{reads++;return new Promise(resolve=>{release=()=>resolve(total);});};
 const kalshi=async(method,path)=>{assert.equal(method,"GET");assert.equal(path,"/portfolio/subaccounts/balances");started=true;return balances;};
 const promise=readMarketFunds({readTotal,kalshi,exchangeIndex:2});
 assert.equal(started,true);assert.equal(reads,1);release();
 assert.deepEqual(await promise,{...total,exchangeIndex:2,exchangeCashCents:804});
 const read=async()=>total;
 await assert.rejects(readMarketFunds({readTotal:read,kalshi:async()=>({subaccount_balances:[{subaccount_number:4,exchange_index:2,balance:"164.8400"}]}),exchangeIndex:2}),/FUNDING_PRIMARY_ACCOUNT_UNAVAILABLE/);
 await assert.rejects(readMarketFunds({readTotal:async()=>({...total,cashCents:16000}),kalshi,exchangeIndex:2}),/FUNDING_BALANCE_SNAPSHOT_MISMATCH/);
 assert.equal((await readMarketFunds({readTotal:read,kalshi,exchangeIndex:3})).exchangeCashCents,0);
});
