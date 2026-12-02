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

test("upgrade uses signed POST, accepts empty 201, and verifies the account tier",async()=>{
  const crypto=require("node:crypto");
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.PASSWORD="unit-test-only";
  process.env.KALSHI_API_ID="test-key";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"}).toString();
  const original=global.fetch;
  const calls=[];
  global.fetch=async(url,opts)=>{
    calls.push({url,method:opts.method});
    assert.ok(opts.headers["KALSHI-ACCESS-SIGNATURE"]);
    if(url.endsWith("/account/api_usage_level/upgrade"))return {ok:true,status:201};
    if(url.endsWith("/account/limits"))return {ok:true,status:200,json:async()=>({usage_tier:"advanced",read:{refill_rate:300,bucket_capacity:900}})};
    throw Error("unexpected request");
  };
  try{
    let status,payload;
    const res={setHeader(){},status(n){status=n;return this},json(p){payload=p;return this}};
    await handler({method:"POST",headers:{},body:{action:"upgrade_api_tier",password:"wrong"}},res);
    assert.equal(status,401);assert.equal(calls.length,0);
    await handler({method:"POST",headers:{},body:{action:"upgrade_api_tier",password:"unit-test-only"}},res);
    assert.equal(status,200);assert.equal(payload.granted,true);
    assert.equal(payload.limits.usage_tier,"advanced");
    assert.deepEqual(calls.map(c=>c.method),["POST","GET"]);
    global.fetch=async(url)=>url.endsWith("/upgrade")?{ok:false,status:403}:{ok:true,status:200,json:async()=>({usage_tier:"basic",read:{refill_rate:200}})};
    await handler({method:"POST",headers:{},body:{action:"upgrade_api_tier",password:"unit-test-only"}},res);
    assert.equal(status,200);assert.equal(payload.granted,false);assert.equal(payload.limits.usage_tier,"basic");
  }finally{global.fetch=original;delete process.env.KALSHI_API_KEY;delete process.env.KALSHI_API_ID}
});
