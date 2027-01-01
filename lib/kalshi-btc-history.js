"use strict";
// Server BTC sample history per session chain (Andrew 2026-12-31):
// rotations/reconnects/phone re-arms create fresh stream
// invocations seeded from the phone tracker, which starved in
// light mode and reset to 1-10 samples — FILTERED_BTC_HISTORY_SHORT
// then ate winners (2000/2015 ET). Every stream records its BTC
// series here (heartbeat + finish); every new arm merges it back,
// so 60s/5-min filter history carries through like auditState.
// In-process only (Vercel), same stated limit as the audit
// registry; the phone seed (now relayed 1/s in light mode too)
// and chain btcHistory are the cross-instance carriers.
const {BtcSeries}=require("./kalshi-btc");
const byChain=new Map(); // chainKey -> BtcSeries
const TTL_MS=60*60*1000;
function record(chainKey,rows,now=Date.now()){
  if(!chainKey||!Array.isArray(rows)||!rows.length)return false;
  let entry=byChain.get(chainKey);
  if(!entry||now-entry.at>TTL_MS){entry={series:new BtcSeries(),at:now};byChain.set(chainKey,entry);}
  entry.series.merge(rows);entry.at=now;
  return true;
}
function rows(chainKey,now=Date.now()){
  const entry=chainKey?byChain.get(chainKey):null;
  if(!entry||now-entry.at>TTL_MS)return[];
  return entry.series.export(now-420000);
}
module.exports={record,rows,_clear:()=>byChain.clear()};
