"use strict";
// Last-150-seconds market audit (Andrew 2026-12-31): every market,
// the server records 1-second rows for the final 150s — Kalshi
// YES/NO ask, BTC price, BTC EMA10 — plus the filter values and
// the buy/no-buy decision, so the copy-logs file can prove
// afterward whether it should have bought and why it didn't.
// Phone fetches audits when reachable and writes them into its
// ledger log; audits recorded while the phone is dark wait here.
// In-process only (Vercel): an audit on another instance may not
// be fetchable — stated limit, same as disarm/supersede.
const byChain=new Map(); // chainKey -> [audit,...]
const MAX_PER_CHAIN=200,TTL_MS=7*24*60*60*1000;
function record(chainKey,audit,now=Date.now()){
  if(!chainKey||!audit?.ticker)return false;
  const rows=(byChain.get(chainKey)??[]).filter(a=>now-a.at<TTL_MS);
  if(!rows.some(a=>a.ticker===audit.ticker&&a.closeTime===audit.closeTime))
    rows.push(audit);
  byChain.set(chainKey,rows.slice(-MAX_PER_CHAIN));
  return true;
}
function list(chainKey,sinceMs=0,now=Date.now()){
  if(!chainKey)return[];
  return (byChain.get(chainKey)??[])
    .filter(a=>now-a.at<TTL_MS&&a.at>sinceMs);
}
module.exports={record,list,_clear:()=>byChain.clear()};
