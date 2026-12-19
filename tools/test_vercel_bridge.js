const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const handler = require("../api/kalshi.js");

async function call(body = {}, method = "POST", headers = {}, query = {}) {
  const out = {statusCode:200,body:null,headers:{}};
  const res = {
    setHeader(key,value) {out.headers[key]=value;return this;},
    status(code) {out.statusCode=code;return this;},
    json(value) {out.body=value;return this;}
  };
  await handler({method,body:JSON.stringify(body),headers,query},res);
  return out;
}

async function authHeaders() {
  const login=await call({action:"start_session",password:process.env.PASSWORD});
  assert.equal(login.statusCode,200);
  return {authorization:"Bearer "+login.body.sessionToken};
}
function withCreds(fn) {
  const orig={id:process.env.KALSHI_API_ID,key:process.env.KALSHI_API_KEY,
    owner:process.env.KALSHI_OWNER_ACCESS_CODE,
    password:process.env.PASSWORD,fetch:global.fetch};
  return Promise.resolve().then(fn).finally(()=>{
    global.fetch=orig.fetch;
    for(const [k,v] of [["KALSHI_API_ID",orig.id],["KALSHI_API_KEY",orig.key],
      ["KALSHI_OWNER_ACCESS_CODE",orig.owner],
      ["PASSWORD",orig.password]]){
      if(v===undefined)delete process.env[k];else process.env[k]=v;
    }
  });
}

test("Live balance requires a password session; only Kalshi ID and key are required upstream",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  delete process.env.KALSHI_OWNER_ACCESS_CODE;
  delete process.env.BINANCE_API_KEY;
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  global.fetch=async(url,request)=>{
    assert.ok(url.endsWith("/portfolio/balance"));
    assert.equal(request.headers["KALSHI-ACCESS-KEY"],"test-id");
    return {ok:true,json:async()=>({balance:15300,portfolio_value:1000})};
  };
  process.env.PASSWORD="balance-test-password";
  const unauthenticated=await call({action:"balance"});
  assert.equal(unauthenticated.statusCode,403);
  assert.equal(unauthenticated.body.error,"TRADING_PASSWORD_REQUIRED");
  const auth=await authHeaders();
  const response=await call({action:"balance"},"POST",auth);
  assert.equal(response.statusCode,200);
  assert.deepEqual(response.body,{equityCents:16300,cashCents:15300});
  delete process.env.KALSHI_API_KEY;
  const missing=await call({action:"balance"},"POST",auth);
  assert.equal(missing.statusCode,503);
  assert.equal(missing.body.error,"KALSHI_NOT_CONFIGURED");
}));

test("Kalshi key formats and invalid key error",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  const pem=privateKey.export({format:"pem",type:"pkcs8"});
  const der=privateKey.export({format:"der",type:"pkcs8"}).toString("base64");
  process.env.KALSHI_API_ID="test-key";
  global.fetch=async()=>({ok:true,json:async()=>({balance:12000,portfolio_value:0})});
  process.env.PASSWORD="balance-test-password";
  const auth=await authHeaders();
  for(const variant of [pem,JSON.stringify(pem),pem.replace(/\n/g,"\\n"),der, "\'"+pem+"\'", Buffer.from(pem).toString("base64"), der.match(/.{1,64}/g).join("\n"), Buffer.from(der,"base64").toString("base64url")]){
    process.env.KALSHI_API_KEY=variant;
    const r=await call({action:"balance"},"POST",auth);
    assert.equal(r.statusCode,200);
    assert.equal(r.body.equityCents,12000);
  }
  process.env.KALSHI_API_KEY="not a private key";
  const failed=await call({action:"balance"},"POST",auth);
  assert.equal(failed.statusCode,503);
  assert.equal(failed.body.error,"KALSHI_PRIVATE_KEY_FORMAT_INVALID");
}));

test("Missing password leaves Kalshi read access working and blocks all live orders",()=>withCreds(async()=>{
  delete process.env.PASSWORD;
  let requests=0;
  global.fetch=async()=>{requests++;throw Error("No unauthenticated orders");};
  const caps=await call({action:"capabilities"});
  assert.equal(caps.statusCode,200);
  assert.equal(caps.body.tradingEnabled,false);
  assert.equal(caps.body.reason,"PASSWORD_NOT_CONFIGURED");
  // authenticate() no longer probes PASSWORD config first (that leaked
  // server configuration to unauthenticated callers): a missing session
  // is a plain 403, and no order/fill request reaches Kalshi either way.
  const order=await call({action:"order",ticker:"KXBTC15M-26NOV281200-00",outcome:"YES",count:3});
  assert.equal(order.statusCode,403);
  assert.equal(order.body.error,"TRADING_PASSWORD_REQUIRED");
  const fills=await call({action:"fills",orderId:"some-order-id"});
  assert.equal(fills.statusCode,403);
  assert.equal(requests,0);
}));

test("Password verified on Start creates a token; bad passwords cannot trade",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="x";
  let requests=0;
  global.fetch=async url=>{
    requests++;
    assert.ok(url.endsWith("/markets/KXBTC15M-26NOV281200-00"));
    return {ok:true,json:async()=>({market:{
      ticker:"KXBTC15M-26NOV281200-00",status:"closed",
      close_time:new Date(Date.now()-60000).toISOString()
    }})};
  };
  const caps=await call({action:"capabilities"});
  assert.equal(caps.body.tradingEnabled,false); // legacy permanently disabled
  assert.equal(caps.body.reason,"PASSWORD_START_AVAILABLE");
  assert.equal(caps.body.patternClockVersion,"monotonic-server-clock-v1");
  assert.ok(Number.isSafeInteger(caps.body.serverTimeMs)&&Math.abs(Date.now()-caps.body.serverTimeMs)<5000);
  const incorrect=await call({action:"start_session",password:"wrong"});
  assert.equal(incorrect.statusCode,401);
  assert.equal(incorrect.body.error,"PASSWORD_INCORRECT");
  assert.equal(requests,0);
  const missing=await call({action:"order",ticker:"KXBTC15M-26NOV281200-00",outcome:"YES",count:3});
  assert.equal(missing.statusCode,403);
  assert.equal(missing.body.error,"TRADING_PASSWORD_REQUIRED");
  const login=await call({action:"start_session",password:"x"});
  assert.equal(login.statusCode,200);
  assert.ok(login.body.sessionToken.length>50);
  assert.ok(login.body.expiresAt>Date.now());
  assert.ok(Number.isSafeInteger(login.body.serverTimeMs)&&Math.abs(Date.now()-login.body.serverTimeMs)<5000);
  const bad=await call({action:"order",ticker:"KXBTC15M-26NOV281200-00",outcome:"YES",count:3},
    "POST",{authorization:"Bearer "+login.body.sessionToken+"a"});
  assert.equal(bad.statusCode,403);
  assert.equal(bad.body.error,"TRADING_SESSION_INVALID");
  assert.equal(requests,0);
  const authorized=await call({action:"order",ticker:"KXBTC15M-26NOV281200-00",outcome:"YES",count:3},
    "POST",{authorization:"Bearer "+login.body.sessionToken});
  assert.equal(authorized.statusCode,409);
  assert.equal(authorized.body.error,"LEGACY_TRADING_DISABLED");
  assert.equal(requests,0);
}));

test("Active BTC fifteen-minute market discovery works without owner code",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  delete process.env.KALSHI_OWNER_ACCESS_CODE;
  global.fetch=async url=>{
    assert.ok(url.includes("/markets?series_ticker=KXBTC15M&status=open"));
    return {ok:true,json:async()=>({markets:[{
      ticker:"KXBTC15M-26NOV281200-00",status:"active",
      close_time:new Date(Date.now()+6*60*1000).toISOString()}]})};
  };
  const r=await call({action:"current_market"});
  assert.equal(r.statusCode,200);
  assert.equal(r.body.market.status,"active");
}));


test("Legacy 69c trading fail-closed even with valid session (audit 2026-12-19)",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({type:"pkcs8",format:"pem"});
  process.env.PASSWORD="x";
  delete process.env.KALSHI_PATTERN_LIVE_ENABLED; // env lost must not re-arm legacy
  let requests=0;
  global.fetch=async()=>{requests++;throw Error("legacy must not reach Kalshi");};
  const login=await call({action:"start_session",password:"x"});
  assert.equal(login.statusCode,200);
  const auth={authorization:"Bearer "+login.body.sessionToken};
  for(const action of ["prepare_order","order"]){
    const r=await call({action,ticker:"KXBTC15M-26NOV281715-15",outcome:"YES",count:1},"POST",auth);
    assert.equal(r.statusCode,409);assert.equal(r.body.error,"LEGACY_TRADING_DISABLED");
  }
  assert.equal(requests,0);
  const caps=await call({action:"capabilities"});
  assert.equal(caps.body.tradingEnabled,false);
}));

test("Kalshi 429 returns a rate-limit error",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  global.fetch=async()=>({ok:false,status:429,headers:{get:name=>name==="X-RateLimit-Reset"?"2.35":null}});
  process.env.PASSWORD="balance-test-password";
  const r=await call({action:"balance"},"POST",await authHeaders());
  assert.equal(r.statusCode,429);
  assert.equal(r.body.error,"KALSHI_RATE_LIMITED");
  assert.equal(r.headers["Retry-After"],"3");
}));

test("Credential diagnostic reports only fixed categories in private runtime logs",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("ed25519");
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="test secret ";
  let calls=0;
  global.fetch=async()=>{calls++;throw Error("No upstream calls for diagnostics");};
  const logs=[],oldInfo=console.info,oldWarn=console.warn;
  console.info=(...args)=>logs.push(args.join(" "));
  console.warn=(...args)=>logs.push(args.join(" "));
  try {
    const r=await call({},"GET",{}, {diagnostic:"1"});
    assert.equal(r.statusCode,200);
    assert.deepEqual(r.body,{ok:true,diagnosticVersion:"credentials-v1"});
    assert.match(logs[0],/"key":"ED25519_OK"/);
    assert.match(logs[0],/"passwordHasOuterWhitespace":true/);
    process.env.KALSHI_API_KEY="-----BEGIN PRIVATE KEY-----\ninvalid\n";
    await call({},"GET",{}, {diagnostic:"1"});
    assert.match(logs[1],/MISSING_PEM_END/);
    const b=await call({action:"balance"},"POST",await authHeaders());
    assert.equal(b.body.error,"KALSHI_PRIVATE_KEY_FORMAT_INVALID");
    assert.match(logs[2],/MISSING_PEM_END/);
    const bad=await call({action:"start_session",password:"test secret"});
    assert.equal(bad.statusCode,401);
    assert.match(logs[3],/KALSHI_START_PASSWORD_MISMATCH/);
    assert.equal(calls,0);
    assert.ok(!logs.join(" ").includes("test secret"));
    assert.ok(!logs.join(" ").includes("test-id"));
    assert.ok(!logs.join(" ").includes("-----BEGIN"));
  }finally{console.info=oldInfo;console.warn=oldWarn;}
}));
test("Ed25519 balance requests use correct Kalshi signing algorithm and path",()=>withCreds(async()=>{
  const {privateKey,publicKey}=crypto.generateKeyPairSync("ed25519");
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  global.fetch=async(url,opts)=>{
    assert.equal(url,"https://external-api.kalshi.com/trade-api/v2/portfolio/balance");
    const ts=opts.headers["KALSHI-ACCESS-TIMESTAMP"];
    assert.ok(crypto.verify(null,Buffer.from(ts+"GET/trade-api/v2/portfolio/balance"),publicKey,
      Buffer.from(opts.headers["KALSHI-ACCESS-SIGNATURE"],"base64")));
    return {ok:true,json:async()=>({balance:12000,portfolio_value:0})};
  };
  process.env.PASSWORD="balance-test-password";
  assert.equal((await call({action:"balance"},"POST",await authHeaders())).statusCode,200);
}));

test("Epoch X-RateLimit-Reset does not impose an hour-long cooldown",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("ed25519");
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="balance-test-password";
  const reset=String(Math.floor(Date.now()/1000)+3);
  global.fetch=async()=>({ok:false,status:429,headers:{get:name=>name==="X-RateLimit-Reset"?reset:null}});
  const r=await call({action:"balance"},"POST",await authHeaders());
  assert.equal(r.statusCode,429);
  assert.ok(Number(r.headers["Retry-After"])<=5,r.headers["Retry-After"]);
}));
test("Network failure on a read is a specific 502, not a generic 500",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("ed25519");
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="balance-test-password";
  global.fetch=async()=>{throw Error("socket hang up");};
  const r=await call({action:"balance"},"POST",await authHeaders());
  assert.equal(r.statusCode,502);
  assert.equal(r.body.error,"KALSHI_UPSTREAM_UNAVAILABLE");
}));
