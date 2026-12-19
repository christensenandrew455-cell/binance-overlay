"use strict";
const crypto=require("node:crypto");
const {fixed}=require("./kalshi-pattern-execution");
const PATH="/portfolio/intra_exchange_instance_transfer";
function fail(code,status=409){throw Object.assign(new Error(code),{status});}
function budgetFor(total,anchor,wager,manual=false){
 if(![total?.equityCents,total?.cashCents,anchor,wager].every(n=>Number.isSafeInteger(n)&&n>=0)||
    anchor<=0||total.cashCents>total.equityCents)fail("FUNDING_INVALID_RISK");
 if((!manual&&total.equityCents<10000)||total.equityCents<=Math.floor(anchor/2))return 0;
 return Math.min(wager,manual?Number.MAX_SAFE_INTEGER:Math.floor(total.equityCents*.30),total.cashCents,manual?Number.MAX_SAFE_INTEGER:60000);
}
// The balance-breakdown in Get Balance can include other subaccounts. Use only
// explicit primary-account rows from Get All Subaccount Balances.
function primaryCash(raw){
 if(!Array.isArray(raw?.subaccount_balances))fail("FUNDING_BALANCES_UNAVAILABLE",503);
 const by=new Map();
 for(const r of raw.subaccount_balances){
  if(r.subaccount_number!==0)continue;
  if(!Number.isSafeInteger(r.exchange_index)||r.exchange_index<0||r.exchange_index>100||by.has(r.exchange_index))
   fail("FUNDING_BALANCES_INVALID",503);
  by.set(r.exchange_index,Math.floor(fixed(r.balance,4)/100));
 }
 if(!by.size)fail("FUNDING_PRIMARY_ACCOUNT_UNAVAILABLE",503);
 return by;
}
// Read distinct API buckets concurrently, rather than waiting between two
// /portfolio/balance requests. Never count cash in another subaccount.
async function readMarketFunds({readTotal,kalshi,exchangeIndex}){
 if(!Number.isSafeInteger(exchangeIndex)||exchangeIndex<0||exchangeIndex>100)
  fail("FUNDING_INVALID_DESTINATION",503);
 const total=await readTotal();
 const balances=await kalshi("GET","/portfolio/subaccounts/balances"); // sequential: 1/sec portfolio bucket, no burst
 if(![total?.cashCents,total?.equityCents].every(n=>Number.isSafeInteger(n)&&n>=0)||total.cashCents>total.equityCents)
  fail("FUNDING_INVALID_RISK",503);
 const by=primaryCash(balances);
 const sum=[...by.values()].reduce((s,n)=>s+n,0);
 if(!Number.isSafeInteger(sum)||Math.abs(sum-total.cashCents)>by.size)
  fail("FUNDING_BALANCE_SNAPSHOT_MISMATCH",503);
 return {...total,exchangeIndex,exchangeCashCents:Math.min(total.cashCents,by.get(exchangeIndex)??0)};
}
function planFunding({total,balances,destination,anchor,wager,now=Date.now(),clientId=crypto.randomUUID(),manual=false,managed=false}){
 if(!Number.isSafeInteger(destination)||destination<0||destination>100)fail("FUNDING_INVALID_DESTINATION");
 const initial=budgetFor(total,anchor,wager,manual);
 // Reserve shard cash for a possible second entry. Original order size unchanged.
 const target=managed&&manual?Math.min(total.cashCents,initial*2):initial,by=primaryCash(balances);
 const sum=[...by.values()].reduce((s,n)=>s+n,0);
 // Snapshots may straddle a transfer. Never treat inconsistent funds as available.
 if(!Number.isSafeInteger(sum)||Math.abs(sum-total.cashCents)>by.size)fail("FUNDING_BALANCE_SNAPSHOT_MISMATCH",503);
 const local=by.get(destination)??0;
 const summary={equityCents:total.equityCents,cashCents:total.cashCents,budgetCents:target,localCents:local,destination};
 if(target===0)return {...summary,state:"unavailable"};
 if(local>=target)return {...summary,state:"ready"};
 const source=[...by.entries()].filter(([i,n])=>i!==destination&&n>0).sort((a,b)=>b[1]-a[1]||a[0]-b[0])[0];
 if(!source)return {...summary,state:"unavailable"};
 const amountCents=Math.min(target-local,source[1],60000);
 return {...summary,state:"transfer",plan:{clientId,source:source[0],destination,amountCents,anchor,wager,expiresAt:now+60_000,...(manual?{manual:true}:{}),...(managed&&manual?{managed:true}:{})}};
}
function transferPayload(p){
 if(!p||typeof p.clientId!=="string"||!/^\p{ASCII}{36}$/u.test(p.clientId)||
    !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(p.clientId)||
    ![p.source,p.destination].every(x=>Number.isSafeInteger(x)&&x>=0&&x<=100)||p.source===p.destination||
    !Number.isSafeInteger(p.amountCents)||p.amountCents<1||p.amountCents>60000)fail("FUNDING_INVALID_PLAN",400);
 return {source:"event_contract",destination:"event_contract",amount:p.amountCents*100,
  client_transfer_id:p.clientId,source_exchange_shard:p.source,destination_exchange_shard:p.destination,
  source_subaccount:0,destination_subaccount:0};
}
async function submitFunding({kalshi,readTotal,plan,now=Date.now}){
 const payload=transferPayload(plan);
 if(!Number.isSafeInteger(plan.expiresAt)||now()>plan.expiresAt)fail("FUNDING_PLAN_STALE");
 const total=await readTotal();
 const balances=await kalshi("GET","/portfolio/subaccounts/balances");
 const fresh=planFunding({total,balances,destination:plan.destination,anchor:plan.anchor,wager:plan.wager,now:now(),manual:plan.manual===true,managed:plan.managed===true});
 if(fresh.state!=="transfer"||fresh.plan.source!==plan.source||fresh.plan.amountCents<plan.amountCents||now()>plan.expiresAt)
  fail("FUNDING_PLAN_STALE");
 // This is a single idempotent internal transfer, not an order. Never retry an unknown write.
 const result=await kalshi("POST",PATH,payload);
 if(typeof result?.transfer_id!=="string"||!result.transfer_id)fail("FUNDING_WRITE_UNCERTAIN",502);
 return {transferId:result.transfer_id};
}
async function fundingStatus(kalshi,clientId){
 if(typeof clientId!=="string"||!/^([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i.test(clientId))
  fail("FUNDING_INVALID_CLIENT_ID",400);
 let cursor="";
 for(let i=0;i<3;i++){
  const page=await kalshi("GET","/portfolio/intra_exchange_instance_transfers?limit=500"+(cursor?"&cursor="+encodeURIComponent(cursor):""));
  if(!Array.isArray(page.transfers))fail("FUNDING_HISTORY_UNAVAILABLE",503);
  const matches=page.transfers.filter(t=>t.client_transfer_id===clientId);
  if(matches.length>1)fail("FUNDING_HISTORY_AMBIGUOUS");
  if(matches.length===1){
   const t=matches[0];
   if(t.source!=="event_contract"||t.destination!=="event_contract"||
      !["pending","complete","failed"].includes(t.status)||
      !Number.isSafeInteger(t.source_exchange_shard)||!Number.isSafeInteger(t.destination_exchange_shard)||
      typeof t.transfer_id!=="string"||!t.transfer_id)fail("FUNDING_HISTORY_INVALID");
   const amount=fixed(t.amount,4);
   if(amount%100!==0)fail("FUNDING_HISTORY_INVALID");
   return {state:t.status,clientId,transferId:t.transfer_id,source:t.source_exchange_shard,destination:t.destination_exchange_shard,amountCents:amount/100};
  }
  cursor=page.cursor||"";
  if(!cursor)break;
 }
 return {state:"unknown",clientId};
}
module.exports={budgetFor,primaryCash,readMarketFunds,planFunding,transferPayload,submitFunding,fundingStatus};
