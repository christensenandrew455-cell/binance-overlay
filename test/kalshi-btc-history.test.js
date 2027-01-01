"use strict";
// Regression (live 2026-12-31, markets closing 2000/2015 ET):
// BTC history reset to 1-10 samples after rotations/reconnects,
// FILTERED_BTC_HISTORY_SHORT ate YES winners (~99.8/99.4c).
// History must carry through the server chain/registry merged
// with a short phone seed; fail closed only if genuinely missing.
const test=require("node:test"),assert=require("node:assert/strict");
const {BtcSeries}=require("../lib/kalshi-btc");
const history=require("../lib/kalshi-btc-history");

test("registry history + short phone seed passes 60s/5min filters",()=>{
  history._clear();
  const t0=1800000000000,target=90000;
  // Stream A collects 360s of flat BTC, records on heartbeat/finish.
  const a=new BtcSeries();
  for(let s=0;s<=360;s++)a.push(t0+s*1000,target+10);
  history.record("chain",a.export(t0),t0+360000);
  // Reconnect: phone seed starved to 2 samples (live btcSamples=1,2,10).
  const b=new BtcSeries();
  b.merge(history.rows("chain",t0+361000));
  b.merge([[t0+361000,target+10],[t0+362000,target+10]]);
  const check=b.filterCheck({side:"YES",targetUsd:target,atMs:t0+362000});
  assert.equal(check.ok,true,JSON.stringify(check));
  // Genuinely missing history still fails closed.
  const empty=new BtcSeries();
  empty.merge([[t0+362000,target+10]]);
  assert.equal(empty.filterCheck({side:"YES",targetUsd:target,atMs:t0+362000}).ok,false);
  history._clear();
});

test("merge dedupes by second and keeps out-of-order older history",()=>{
  const b=new BtcSeries();
  b.merge([[5000,100],[6000,101]]);
  b.merge([[1000,99],[5000,100.5],[2000,99.5]]);
  assert.deepEqual(b.export(0),[[1000,99],[2000,99.5],[5000,100.5],[6000,101]]);
});
