"use strict";
// Opt-in real order execution for the standalone research runner. No API calls on import.
const fs=require("node:fs"), crypto=require("node:crypto"), os=require("node:os"), path=require("node:path");
const {orderPayload,confirmedIOC,reconcileFills}=require("./kalshi-pattern-execution");
function buildOrder(market,signal,clientId){
 if(!market||market.ticker!==signal.market||!market.ticker.startsWith("KXBTC15M-")||
    !["yes","no"].includes(signal.side)||!Number.isSafeInteger(market.exchangeIndex)||market.exchangeIndex<0||
    !Number.isFinite(signal.price)||signal.price<.10||signal.price>.30)throw Error("INVALID_EXPERIMENT_ORDER");
 return orderPayload({ticker:market.ticker,side:signal.side.toUpperCase(),action:"BUY",
  count:"1.00",limit:signal.price.toFixed(4),clientId,exchangeIndex:market.exchangeIndex});
}
function createLive({enabled,apiKeyId,get,post,log,now=Date.now,dir=os.homedir()}){
 const state={enabled,attempt:null,busy:false,blocked:null};
 let task=null;
 const hash=crypto.createHash("sha256").update(apiKeyId).digest("hex").slice(0,20);
 const journal=path.join(dir,".kalshi-orderflow-"+hash+".json");
 function save(){
  const tmp=journal+".tmp";
  fs.writeFileSync(tmp,JSON.stringify(state.attempt),{mode:0o600});fs.renameSync(tmp,journal);
 }
 if(enabled&&fs.existsSync(journal)){
  const old=JSON.parse(fs.readFileSync(journal,"utf8"));
  if(!Number.isFinite(old.at)||now()-old.at<86400000||!["SETTLED","NO_FILL"].includes(old.status)){
   state.attempt=old;state.blocked="PREVIOUS_ATTEMPT_LOCK";
  }
  else {fs.unlinkSync(journal);}
 }
 function event(status,data={}){
  Object.assign(state.attempt,{status,...data});save();log("live_"+status.toLowerCase(),{attempt:state.attempt});
 }
 async function reconcile(){
  const p=state.attempt;
  if(!p?.receipt||!p.order||!["FILLED","FILL_PENDING","NO_FILL","RECONCILED"].includes(p.status))return;
  const result=await get("/trade-api/v2/portfolio/fills",{order_id:p.receipt.orderId,exchange_index:p.order.exchange_index,limit:100});
  if(result.cursor||!Array.isArray(result.fills))throw Error("FILL_HISTORY_INCOMPLETE");
  const totals=reconcileFills(result.fills,p.order,p.receipt,p.side.toUpperCase());
  event(Number(totals.quantity)>0?"RECONCILED":"NO_FILL",{totals,fills:result.fills});
 }
 async function tryEntry(market,signal,fresh){
  if(!enabled||state.busy||state.attempt||state.blocked)return;
  state.busy=true;
  try{
   if(now()-signal.at>750||market.closeAt-now()<5000||!fresh())return;
   // Read-only preflight: no preexisting positions and enough cash on the market shard.
   const [positions,balance]=await Promise.all([
    get("/trade-api/v2/portfolio/positions",{count_filter:"position",limit:1000}),
    get("/trade-api/v2/portfolio/balance",{exchange_index:market.exchangeIndex})
   ]);
   if(!Array.isArray(positions.market_positions)||positions.cursor||
      positions.market_positions.some(p=>typeof p.position_fp!=="string"||!Number.isFinite(Number(p.position_fp))||Number(p.position_fp)!==0)||
      !Number.isSafeInteger(Number(balance.balance))||Number(balance.balance)<100){
    state.blocked="ACCOUNT_PREFLIGHT_FAILED";log("live_reject",{reason:state.blocked});return;
   }
   if(now()-signal.at>1200||market.closeAt-now()<5000||!fresh()){log("live_reject",{reason:"SIGNAL_CHANGED_DURING_PREFLIGHT"});return;}
   const clientId=crypto.randomUUID(),order=buildOrder(market,signal,clientId);
   const attempt={at:now(),signalAt:signal.at,market:market.ticker,closeAt:market.closeAt,side:signal.side,quotedPrice:signal.price,order,status:"SUBMITTING"};
   // Exclusive durable claim before the POST. No automatic retry, even after timeout.
   const fd=fs.openSync(journal,"wx",0o600);
   try{fs.writeFileSync(fd,JSON.stringify(attempt));fs.fsyncSync(fd);}finally{fs.closeSync(fd);}
   state.attempt=attempt;log("live_submit",{attempt});
   try{
    const raw=await post("/trade-api/v2/portfolio/events/orders",order);
    const receipt=confirmedIOC(raw,order);
    event(Number(receipt.filled)>0?"FILLED":"NO_FILL",{receipt,raw,roundTripMs:now()-attempt.at});
   }catch(e){event("UNKNOWN",{reason:e.message});state.blocked="UNKNOWN_ORDER_DO_NOT_RETRY";return;}
   try{await reconcile();}catch(e){event("FILL_PENDING",{reason:e.message});}
  }catch(e){state.blocked="LIVE_PREFLIGHT_OR_JOURNAL_ERROR";log("live_reject",{reason:e.message});}
  finally{state.busy=false;}
 }
 function onSignal(market,signal,fresh){
  if(!enabled||state.busy||state.attempt||state.blocked)return;
  task=tryEntry(market,signal,fresh);
 }
 async function poll(){
  if(!enabled||state.busy||!state.attempt)return;
  const p=state.attempt;
  if(!["FILLED","FILL_PENDING","RECONCILED"].includes(p.status))return;
  state.busy=true;
  try{
   if(p.status!=="RECONCILED")await reconcile();
   if(state.attempt.status!=="RECONCILED"||now()<p.closeAt+2000)return;
   const m=(await get("/trade-api/v2/markets/"+encodeURIComponent(p.market))).market;
   if(!["yes","no"].includes(m?.result)||!["settled","finalized"].includes(m.status))return;
   const t=state.attempt.totals,win=m.result===p.side;
   event("SETTLED",{result:m.result,win,pnlMicros:(win?Math.round(Number(t.quantity)*1000000):0)-t.notionalMicros-t.feeMicros});
  }catch(e){log("live_reconcile_wait",{reason:e.message});}finally{state.busy=false;}
 }
 return {state,onSignal,poll,drain:async()=>{await task;while(state.busy)await new Promise(r=>setTimeout(r,50));}};
}
module.exports={buildOrder,createLive};
