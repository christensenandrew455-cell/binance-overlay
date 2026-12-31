"use strict";
const test=require("node:test");
const assert=require("node:assert/strict");
const {startSession,startHistorySession,authenticate,refreshSession}=require("../api/device-auth");
const handler=require("../api/kalshi");
test("passwordless history session cannot authorize trading, and trading scope cannot authorize history",async()=>{
  process.env.PASSWORD="unit-test-only";
  process.env.KALSHI_API_KEY="test-history-key-material";
  let payload;
  const res={setHeader(){},status(code){assert.equal(code,200);return this},json(value){payload=value}};
  await handler({method:"POST",headers:{},body:{action:"history_session"}},res);
  const history=payload.sessionToken;
  const trade=startSession({password:process.env.PASSWORD}).sessionToken;
  const req=t=>({headers:{authorization:"Bearer "+t}});
  assert.doesNotThrow(()=>authenticate(req(history),"kalshi-history-v1"));
  assert.throws(()=>authenticate(req(history)));
  assert.throws(()=>authenticate(req(trade),"kalshi-history-v1"));
  assert.doesNotThrow(()=>authenticate(req(trade)));
});
test("history bridge refuses unsafe paths and unapproved series before making upstream calls",async()=>{
  process.env.PASSWORD="unit-test-only";
  const token=startHistorySession().sessionToken;
  for(const path of ["/portfolio/balance","/portfolio/events/orders","/account/limits","/markets?series_ticker=INVALID&limit=1000","/markets?series_ticker=KXSOL15M&limit=1001","/markets/candlesticks?market_tickers=KXSOL15M-FAKE&start_ts=0&end_ts=9999999&period_interval=1","//example.com","/historical/markets/../candlesticks?start_ts=0&end_ts=900&period_interval=1"]){
    let status,payload;
    const res={setHeader(){},status(n){status=n;return this},json(p){payload=p;return this}};
    await handler({method:"POST",headers:{authorization:"Bearer "+token},body:{action:"history_get",path}},res);
    assert.equal(status,400,path);assert.equal(payload.error,"INVALID_HISTORY_PATH");
  }
});

test("history token is not a password oracle and orders session lasts 8h",()=>{
  process.env.PASSWORD="correct horse battery staple";
  process.env.KALSHI_API_KEY="test-history-key-material";
  const crypto=require("node:crypto");
  const history=startHistorySession();
  const [data,mac]=history.sessionToken.split(".");
  // Recompute the MAC an attacker would test password guesses against if the
  // history token were password-keyed; it must not match.
  const guessKey=crypto.createHash("sha256")
    .update("kalshi-start-session-v1\0").update(process.env.PASSWORD,"utf8").digest();
  const guessMac=crypto.createHmac("sha256",guessKey).update(data).digest("base64url");
  assert.notEqual(mac,guessMac);
  const trade=startSession({password:process.env.PASSWORD});
  const hours=(trade.expiresAt-Date.now())/3600000;
  assert.ok(hours>7.9&&hours<=8,"orders session must expire within 8h, got "+hours);
  // History scope fails closed without server key material.
  delete process.env.KALSHI_API_KEY;
  assert.throws(()=>startHistorySession(),/HISTORY_NOT_CONFIGURED/);
});

test("refresh extends 8h token but chain dies 7 days after password",()=>{
  process.env.PASSWORD="test-password";
  const req=t=>({headers:{authorization:"Bearer "+t}});
  const first=startSession({password:process.env.PASSWORD});
  const refreshed=refreshSession(req(first.sessionToken));
  assert.doesNotThrow(()=>authenticate(req(refreshed.sessionToken)));
  assert.ok(refreshed.expiresAt>=first.expiresAt);
  // Forged/expired/history tokens cannot refresh into trading.
  assert.throws(()=>refreshSession(req("bad.token")));
  process.env.KALSHI_API_KEY="test-key";
  assert.throws(()=>refreshSession(req(startHistorySession().sessionToken)));
  // Chain cap: a token whose password auth was 7 days ago is dead
  // even if its own expiry is in the future.
  const crypto=require("node:crypto");
  const now=Date.now();
  const data=Buffer.from(JSON.stringify({scope:"kalshi-orders-v1",
    issuedAt:now,expiresAt:now+3600000,authAt:now-7*24*3600000,
    nonce:"00"})).toString("base64url");
  const key=crypto.createHash("sha256")
    .update("kalshi-start-session-v1\0").update(process.env.PASSWORD,"utf8").digest();
  const mac=crypto.createHmac("sha256",key).update(data).digest("base64url");
  assert.throws(()=>authenticate(req(data+"."+mac)),/TRADING_SESSION_EXPIRED/);
  assert.throws(()=>refreshSession(req(data+"."+mac)));
});
