"use strict";
// Server-side entry preparation. PREVIEW ONLY: this module has no order transport.
// Moving a live write here requires a durable, account-wide authorization/claim
// and reconciliation protocol that survives overlapping serverless instances.
const {performance}=require("node:perf_hooks");
const {directEvidence,RULE_ID}=require("./kalshi-60-live");
const {accountPositions}=require("./kalshi-pattern-gateway");
const {primaryCash,budgetFor}=require("./kalshi-pattern-funding");
const {conservativeBudget,directEntryLimit,orderPayload,format}=require("./kalshi-pattern-execution");
const crypto=require("node:crypto");
const RISK_TTL_MS=2500, REFRESH_MS=1250, MAX_QUOTE_AGE_MS=250;
const fail=(code)=>{throw Error(code);};
function validPolicy(anchor,wager){
 return Number.isSafeInteger(anchor)&&anchor>0&&Number.isSafeInteger(wager)&&wager>0;
}
// The three independent reads are completed before an eligible signal. Never
// trust client cash or count other subaccounts. A failed refresh clears readiness.
async function readFastRisk({kalshi,readTotal,now=Date.now}){
 const startedAt=now();
 const [total,balances,positions]=await Promise.all([
  readTotal(),kalshi("GET","/portfolio/subaccounts/balances"),accountPositions(kalshi)
 ]);
 if(![total?.cashCents,total?.equityCents].every(n=>Number.isSafeInteger(n)&&n>=0)||
    total.cashCents>total.equityCents)fail("INVALID_RISK_STATE");
 const by=primaryCash(balances);
 const sum=[...by.values()].reduce((s,n)=>s+n,0);
 if(!Number.isSafeInteger(sum)||Math.abs(sum-total.cashCents)>by.size)fail("FUNDING_BALANCE_SNAPSHOT_MISMATCH");
 return {startedAt,preparedAt:now(),total:{...total},by,open:positions.length!==0};
}
class FastEntryPreview {
 constructor({claims,anchorCents,wagerCents,readRisk,now=Date.now}){
  if(!validPolicy(anchorCents,wagerCents)||!Array.isArray(claims)||claims.length<1||claims.length>4)
   fail("INVALID_FAST_PREVIEW_POLICY");
  this.claims=new Map(claims.map(c=>[c.ticker,{...c,
   clientId:crypto.createHash("sha256").update("pattern-entry:"+c.ticker).digest("hex").slice(0,32)}]));
  this.anchorCents=anchorCents;this.wagerCents=wagerCents;this.readRisk=readRisk;this.now=now;
  this.anchors=new Map();this.prepared=new Map();this.risk=null;this.blocked=new Map();
  this.closed=false;this.fired=false;this.timer=null;this.refreshing=false;this.started=false;
 }
 async refresh(){
  if(this.closed||this.fired||this.refreshing)return;
  this.refreshing=true;
  try{
   const risk=await this.readRisk();
   if(this.closed||this.fired)return;
   const at=this.now();
   if(!Number.isSafeInteger(risk.startedAt)||!Number.isSafeInteger(risk.preparedAt)||
      risk.startedAt>risk.preparedAt||risk.preparedAt>at||at-risk.startedAt>RISK_TTL_MS)
    fail("FAST_RISK_STALE");
   const prepared=new Map();
   for(const c of this.claims.values()){
    const funds={...risk.total,exchangeCashCents:Math.min(risk.total.cashCents,risk.by.get(c.exchangeIndex)??0)};
    const target=budgetFor(funds,this.anchorCents,this.wagerCents,true);
    const budget=conservativeBudget({...funds,anchorCents:this.anchorCents,wagerCents:this.wagerCents,
     openExposureCents:risk.open?1:0,manual:true,feeReserveUnits:200,limitUnits:2000});
    const reason=risk.open?"OPEN_POSITION_EXISTS":budget.locked?"PATTERN_DRAWDOWN_LOCK":
      funds.exchangeCashCents<target?"PATTERN_FUNDING_REQUIRED":budget.maxCount<1?"PATTERN_BUDGET_UNAVAILABLE":null;
    // Precompute the risk-limited stake and invariant order fields, not a
    // guessed fill price. Exact quantity and cap depend on the incoming ask.
    prepared.set(c.ticker,{funds,budgetCents:budget.budgetCents,reason});
   }
   this.prepared=prepared;this.risk=risk;
  }catch(e){
   this.prepared.clear();this.risk=null;
   // Don't keep hammering on a rate limit; resume only with a new preview.
   if(e?.status===429)this.stop();
  }finally{this.refreshing=false;}
 }
 start(){
  if(this.closed||this.started)return;
  this.started=true;
  const loop=async()=>{
   await this.refresh();
   if(!this.closed&&!this.fired)this.timer=setTimeout(loop,REFRESH_MS);
  };
  void loop();
 }
 stop(){
  this.closed=true;clearTimeout(this.timer);this.risk=null;this.prepared.clear();this.anchors.clear();
 }
 invalidate(ticker){this.anchors.delete(ticker);}
 // Synchronous hot path. No HTTP, DB, timer, phone round trip, or order write.
 // Returns the exact order that WOULD be sent, for offline assertions only.
 observe(q){
  const begin=performance.now(),at=this.now();
  if(this.closed||this.fired||!q)return null;
  const c=this.claims.get(q.ticker),close=Date.parse(c?.closeTime);
  if(!c||q.closeTime!==c.closeTime||q.exchangeIndex!==c.exchangeIndex||
     !Number.isSafeInteger(q.observedAt)||!Number.isSafeInteger(q.exchangeAt)||
     q.observedAt>at||at-q.observedAt>MAX_QUOTE_AGE_MS||
     at-q.exchangeAt>MAX_QUOTE_AGE_MS||q.exchangeAt-at>MAX_QUOTE_AGE_MS||
     q.observedAt<close-120000||at>=close){if(c)this.invalidate(c.ticker);return null;}
  const anchors=this.anchors.get(q.ticker)??{};
  this.anchors.set(q.ticker,anchors);
  for(const side of ["YES","NO"]){
   const ask=side==="YES"?q.yesAsk:10000-q.yesBid;
   if(ask>0&&ask<=1000)anchors[side]=q;
  }
  for(const side of ["YES","NO"]){
   const rule=directEvidence(anchors[side],q,RULE_ID,side==="NO");
   if(!rule)continue;
   const p=this.prepared.get(q.ticker);
   let reason=!this.risk||at-this.risk.startedAt>RISK_TTL_MS?"FAST_RISK_NOT_READY":p?.reason;
   if(!p&&!reason)reason="FAST_RISK_NOT_READY";
   let budget,limitUnits,order;
   if(!reason){
    budget=conservativeBudget({...p.funds,anchorCents:this.anchorCents,wagerCents:this.wagerCents,
     openExposureCents:0,manual:true,feeReserveUnits:200,limitUnits:rule.limitUnits});
    if(budget.maxCount<1)reason="PATTERN_BUDGET_UNAVAILABLE";
    else{
     limitUnits=directEntryLimit(rule.limitUnits,budget);
     order=orderPayload({ticker:q.ticker,side,action:"BUY",count:format(budget.maxCount*100,2),
      limit:format(limitUnits,4),clientId:c.clientId,exchangeIndex:c.exchangeIndex});
    }
   }
   const timing={exchangeToServerMs:q.observedAt-q.exchangeAt,
    signalAgeMs:at-q.observedAt,riskAgeMs:this.risk?at-this.risk.startedAt:null,
    processingMs:Math.round((performance.now()-begin)*1000)/1000};
   if(reason){
    const key=q.ticker+":"+side;
    if(this.blocked.get(key)===reason)continue;
    this.blocked.set(key,reason);
    return {ticker:q.ticker,side,askUnits:rule.limitUnits,reason,timing};
   }
   // Preview one account-wide attempt; do not model an unverified fill or
   // assume the risk budget is reusable across subsequent markets.
   this.fired=true;clearTimeout(this.timer);
   return {ticker:q.ticker,side,askUnits:rule.limitUnits,limitUnits,
    count:budget.maxCount,budgetCents:budget.budgetCents,reason:"WOULD_SUBMIT",timing,order};
  }
  return null;
 }
}
module.exports={FastEntryPreview,readFastRisk,validPolicy,RISK_TTL_MS,MAX_QUOTE_AGE_MS};
