"use strict";
const test=require("node:test");
const assert=require("node:assert/strict");
const {startSession,authenticate}=require("../api/device-auth");
const handler=require("../api/kalshi");
test("history scope cannot authorize trading, and trading scope cannot authorize history",()=>{
  process.env.PASSWORD="unit-test-only";
  const history=startSession({password:process.env.PASSWORD},"kalshi-history-v1").sessionToken;
  const trade=startSession({password:process.env.PASSWORD}).sessionToken;
  const req=t=>({headers:{authorization:"Bearer "+t}});
  assert.doesNotThrow(()=>authenticate(req(history),"kalshi-history-v1"));
  assert.throws(()=>authenticate(req(history)));
  assert.throws(()=>authenticate(req(trade),"kalshi-history-v1"));
  assert.doesNotThrow(()=>authenticate(req(trade)));
});
test("history bridge refuses unsafe paths and unapproved series before making upstream calls",async()=>{
  process.env.PASSWORD="unit-test-only";
  const token=startSession({password:process.env.PASSWORD},"kalshi-history-v1").sessionToken;
  for(const path of ["/portfolio/balance","/portfolio/events/orders","/account/limits?other=1","/markets?series_ticker=KXBTC15M&limit=1000","/markets?series_ticker=KXSOL15M&limit=1001","/markets/candlesticks?market_tickers=KXSOL15M-FAKE&start_ts=0&end_ts=9999999&period_interval=1","//example.com","/historical/markets/../candlesticks?start_ts=0&end_ts=900&period_interval=1"]){
    let status,payload;
    const res={setHeader(){},status(n){status=n;return this},json(p){payload=p;return this}};
    await handler({method:"POST",headers:{authorization:"Bearer "+token},body:{action:"history_get",path}},res);
    assert.equal(status,400,path);assert.equal(payload.error,"INVALID_HISTORY_PATH");
  }
});
