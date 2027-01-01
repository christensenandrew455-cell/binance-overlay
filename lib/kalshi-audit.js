"use strict";
// Last-150-seconds market audit (Andrew 2026-12-31): every market,
// the server records 1-second rows for the final 150s — Kalshi
// YES/NO ask, BTC price, BTC EMA10, Kalshi EMA10 — plus filter
// values and the buy/no-buy decision, so copy-logs can prove
// afterward whether it should have bought and why it didn't.
//
// Live 1099 bug: a stream finish (rotation/supersede/disconnect)
// emitted an audit long before the window, and first-wins dedupe
// in this registry AND on the phone poisoned the market — the
// final audit with rows/decision was discarded, leaving null
// SESSION_EXPIRED headers and zero rows. Fix: audits MERGE.
// Partial audits contribute rows; later/final audits fill the
// header. Nothing is first-wins anymore.
// In-process only (Vercel): an audit recorded on another instance
// may not be fetchable until a fetch lands on that instance —
// phone retries every 60s and rows also arrive live when connected.
const byChain=new Map(); // chainKey -> [audit,...]
const MAX_PER_CHAIN=200,TTL_MS=7*24*60*60*1000;
function mergeAudit(prev,next){
  if(!prev)return next;
  const rows=new Map();
  for(const r of prev.rows??[])if(Array.isArray(r))rows.set(r[0],r);
  for(const r of next.rows??[])if(Array.isArray(r))rows.set(r[0],r);
  const pick=(a,b)=>b!==null&&b!==undefined?b:a;
  // Classification verdict: first non-null wins. The first leave
  // crossing decides the market; a later stream that never saw
  // the lock (or re-detects) must not overwrite side/eligible/
  // filter with its own blank or different verdict (live 1120:
  // classified FILTERED market headered NO_HIT10).
  const verdict=(a,b)=>a!==null&&a!==undefined?a:b;
  return {...prev,...next,
    targetUsd:pick(prev.targetUsd,next.targetUsd),
    side:verdict(prev.side,next.side),
    hitAtMs:verdict(prev.hitAtMs,next.hitAtMs),
    eligible:verdict(prev.eligible,next.eligible),
    idleReason:verdict(prev.idleReason,next.idleReason),
    filter:verdict(prev.filter,next.filter),
    buyFired:prev.buyFired===true||next.buyFired===true,
    sellFired:prev.sellFired===true||next.sellFired===true,
    sellGate:pick(prev.sellGate,next.sellGate),
    final:prev.final===true||next.final===true,
    endReason:next.final?next.endReason:prev.endReason,
    at:Math.max(prev.at??0,next.at??0),
    rows:[...rows.values()].sort((a,b)=>b[0]-a[0])};
}
function record(chainKey,audit,now=Date.now()){
  if(!chainKey||!audit?.ticker)return false;
  let rows=(byChain.get(chainKey)??[]).filter(a=>now-a.at<TTL_MS);
  const i=rows.findIndex(a=>a.ticker===audit.ticker&&a.closeTime===audit.closeTime);
  if(i>=0)rows[i]=mergeAudit(rows[i],audit);else rows.push(audit);
  byChain.set(chainKey,rows.slice(-MAX_PER_CHAIN));
  return true;
}
function list(chainKey,sinceMs=0,now=Date.now()){
  if(!chainKey)return[];
  return (byChain.get(chainKey)??[])
    .filter(a=>now-a.at<TTL_MS&&a.at>=sinceMs);
}
module.exports={record,list,mergeAudit,_clear:()=>byChain.clear()};
