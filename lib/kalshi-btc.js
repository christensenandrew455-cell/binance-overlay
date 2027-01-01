"use strict";
// BTC (BRTI) 1-second series + Andrew's buy filters and sell gate
// (approved 2026-12-30). The 100-day model used 1s BTC samples, so
// live BRTI ticks (5hz) are downsampled to one sample per second
// (last tick of each second) before any filter/EMA math.
//
// Buy filters at the leave-10 crossing (all must pass):
//  - all 24 hours (Andrew 2026-12-30: no time-of-day gate)
//  - BTC within $34 of the market target (absolute distance)
//  - BTC not falling over the prior 60s, oriented toward the
//    bought side (YES: price now >= 60s ago; NO: price now <= 60s ago)
//  - prior 5-minute BTC range < $190
// Sell gate: BTC EMA10 oriented toward the bought side falling
// over 15s (EMA now <= EMA 15s ago).
// Missing/stale/short BTC history fails closed: no buy, no sell.
const FILTER_MAX_DISTANCE_USD=34;
const FILTER_MAX_RANGE_5M_USD=190;
const FILTER_NOT_FALLING_MS=60000;
const FILTER_RANGE_MS=300000;
const EMA_PERIOD_S=10;
const EMA_FALL_MS=15000;
const MAX_SAMPLE_AGE_MS=5000;   // latest sample must be this fresh
const LOOKBACK_TOLERANCE_MS=5000;
const KEEP_MS=420000;           // 7 minutes of history is plenty

class BtcSeries{
  constructor(){this.samples=[];} // [{t:ms,p:usd}] ascending, ~1/s
  push(t,p){
    if(!Number.isSafeInteger(t)||t<=0||!Number.isFinite(p)||p<=0)return;
    const last=this.samples[this.samples.length-1];
    if(last&&t<last.t)return;
    if(last&&Math.floor(t/1000)===Math.floor(last.t/1000)){
      last.t=t;last.p=p; // last tick of the second wins
    }else this.samples.push({t,p});
    const cutoff=t-KEEP_MS;
    while(this.samples.length&&this.samples[0].t<cutoff)this.samples.shift();
  }
  seed(rows){
    if(!Array.isArray(rows))return;
    for(const r of rows){
      if(Array.isArray(r)&&r.length===2)this.push(r[0],Number(r[1]));
      else if(r&&typeof r==="object")this.push(r.t,Number(r.p));
    }
  }
  // Merge history from another series/seed (registry + phone +
  // chain can overlap and arrive out of order; push() alone would
  // drop everything older than the newest sample, which is how
  // rotations/reconnects reset history to a few samples and
  // FILTERED_BTC_HISTORY_SHORT ate winners live 2026-12-31).
  // Dedupe by second, latest tick wins, prune to KEEP_MS.
  merge(rows){
    if(!Array.isArray(rows))return;
    const bySec=new Map();
    for(const s of this.samples)bySec.set(Math.floor(s.t/1000),s);
    for(const r of rows){
      const t=Array.isArray(r)?r[0]:r?.t,p=Number(Array.isArray(r)?r[1]:r?.p);
      if(!Number.isSafeInteger(t)||t<=0||!Number.isFinite(p)||p<=0)continue;
      const sec=Math.floor(t/1000),prev=bySec.get(sec);
      if(!prev||t>=prev.t)bySec.set(sec,{t,p});
    }
    this.samples=[...bySec.values()].sort((a,b)=>a.t-b.t);
    const last=this.samples[this.samples.length-1];
    if(last)this.samples=this.samples.filter(s=>s.t>=last.t-KEEP_MS);
  }
  // Compact [[ms,price],...] for arm seeding / autonomous chain.
  export(sinceMs=0){
    return this.samples.filter(s=>s.t>=sinceMs).map(s=>[s.t,s.p]);
  }
  latestAtOrBefore(atMs){
    let lo=0,hi=this.samples.length-1,found=null;
    while(lo<=hi){
      const mid=(lo+hi)>>1;
      if(this.samples[mid].t<=atMs){found=this.samples[mid];lo=mid+1;}
      else hi=mid-1;
    }
    return found;
  }
  // {ok:true} or {ok:false,reason}. side YES/NO, target = price to beat.
  filterCheck({side,targetUsd,atMs}){
    if(!["YES","NO"].includes(side)||!Number.isFinite(targetUsd)||targetUsd<=0)
      return{ok:false,reason:"BTC_TARGET_MISSING"};
    const now=this.latestAtOrBefore(atMs);
    if(!now||atMs-now.t>MAX_SAMPLE_AGE_MS)
      return{ok:false,reason:"BTC_DATA_MISSING"};
    const distanceUsd=now.p-targetUsd;
    if(Math.abs(distanceUsd)>FILTER_MAX_DISTANCE_USD)
      return{ok:false,reason:"BTC_TOO_FAR_FROM_TARGET",btcUsd:now.p,distanceUsd};
    const ago60=this.latestAtOrBefore(atMs-FILTER_NOT_FALLING_MS);
    if(!ago60||(atMs-FILTER_NOT_FALLING_MS)-ago60.t>LOOKBACK_TOLERANCE_MS)
      return{ok:false,reason:"BTC_HISTORY_SHORT"};
    const sign=side==="YES"?1:-1;
    const oriented60sUsd=sign*(now.p-ago60.p);
    if(oriented60sUsd<0)return{ok:false,reason:"BTC_FALLING_60S",
      btcUsd:now.p,distanceUsd,oriented60sUsd};
    const start=atMs-FILTER_RANGE_MS;
    const first=this.samples.find(s=>s.t>=start-LOOKBACK_TOLERANCE_MS);
    if(!first||first.t>start+LOOKBACK_TOLERANCE_MS)
      return{ok:false,reason:"BTC_HISTORY_SHORT"};
    let hi=-Infinity,lo=Infinity;
    for(const s of this.samples){
      if(s.t<start||s.t>atMs)continue;
      if(s.p>hi)hi=s.p;
      if(s.p<lo)lo=s.p;
    }
    if(!(hi-lo<FILTER_MAX_RANGE_5M_USD))
      return{ok:false,reason:"BTC_RANGE_5M_TOO_WIDE",
        btcUsd:now.p,distanceUsd,oriented60sUsd,range5mUsd:hi-lo};
    return{ok:true,btcUsd:now.p,distanceUsd,oriented60sUsd,
      range5mUsd:hi-lo};
  }
  // EMA10 of oriented distance (sign*(price-target)) on 1s samples;
  // true when EMA now <= EMA 15s ago. Needs samples spanning the
  // EMA warmup + 15s; short history = false (hold, never sell blind).
  emaFalling(args){return this.emaDetail(args).falling;}
  // Same gate, with the numbers exposed for audit/logging: a sell
  // that fires far below the 7c line (live 2027-01-01 00:27 ET,
  // bid 1.4c) must be provable as EMA-gate delay vs execution lag.
  emaDetail({side,targetUsd,atMs}){
    const no={falling:false,emaNow:null,emaAgo:null};
    if(!["YES","NO"].includes(side)||!Number.isFinite(targetUsd)||targetUsd<=0)
      return no;
    const sign=side==="YES"?1:-1;
    const rows=this.samples.filter(s=>s.t<=atMs);
    if(rows.length<EMA_PERIOD_S+16)return no;
    const last=rows[rows.length-1];
    if(atMs-last.t>MAX_SAMPLE_AGE_MS)return no;
    const alpha=2/(EMA_PERIOD_S+1);
    let ema=sign*(rows[0].p-targetUsd);
    const emas=[{t:rows[0].t,ema}];
    for(let i=1;i<rows.length;i++){
      ema=alpha*(sign*(rows[i].p-targetUsd))+(1-alpha)*ema;
      emas.push({t:rows[i].t,ema});
    }
    const nowEma=emas[emas.length-1].ema;
    let ago=null;
    for(const e of emas)if(e.t<=atMs-EMA_FALL_MS)ago=e;else break;
    if(!ago||(atMs-EMA_FALL_MS)-ago.t>LOOKBACK_TOLERANCE_MS)return no;
    const round=v=>Math.round(v*100)/100;
    return{falling:nowEma<=ago.ema,emaNow:round(nowEma),emaAgo:round(ago.ema)};
  }
}
module.exports={BtcSeries,
  FILTER_MAX_DISTANCE_USD,FILTER_MAX_RANGE_5M_USD,
  FILTER_NOT_FALLING_MS,FILTER_RANGE_MS,EMA_PERIOD_S,EMA_FALL_MS};
