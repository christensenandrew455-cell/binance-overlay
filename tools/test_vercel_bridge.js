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
  assert.equal(caps.body.tradingEnabled,true);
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
  assert.equal(authorized.body.error,"OUTSIDE_TRADE_WINDOW");
  assert.equal(requests,1);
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


test("69c IOC ceiling for YES and NO, with no second price check",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="x";
  const RealDate=global.Date;
  const fixed=RealDate.parse("2026-11-28T17:07:00-05:00");
  global.Date=class extends RealDate {
    constructor(...args){if(args.length)super(...args);else super(fixed);}
    static now(){return fixed;}
  };
  try {
    const login=await call({action:"start_session",password:"x"});
    assert.equal(login.statusCode,200);
    const captured=[];
    global.fetch=async(url,opts)=>{
      if(url.endsWith("/markets/KXBTC15M-26NOV281715-15"))
        return {ok:true,json:async()=>({market:{status:"active",exchange_index:2,close_time:new RealDate(fixed+8*60000).toISOString()}})};
      if(url.endsWith("/portfolio/balance")||url.endsWith("/portfolio/balance?exchange_index=2"))
        return {ok:true,json:async()=>({balance:21000,portfolio_value:0})};
      if(url.endsWith("/portfolio/events/orders") && opts.method==="POST"){
        captured.push(JSON.parse(opts.body));
        return {ok:true,json:async()=>({order_id:"id123456",fill_count:"0.00",remaining_count:"0.00"})};
      }
      throw Error("Unexpected API request: "+url);
    };
    const auth={authorization:"Bearer "+login.body.sessionToken};
    for(const outcome of ["YES","NO"]){
      const r=await call({action:"order",ticker:"KXBTC15M-26NOV281715-15",outcome,count:10},"POST",auth);
      assert.equal(r.statusCode,200,JSON.stringify(r.body));
      assert.equal(r.body.fillCount,"0.00");
      assert.equal(r.body.remainingCount,"0.00");
    }
    assert.deepEqual(captured.map(o=>({side:o.side,price:o.price})),[
      {side:"bid",price:"0.6900"},{side:"ask",price:"0.3100"}
    ]);
    assert.ok(captured.every(o=>o.time_in_force==="immediate_or_cancel"&&o.exchange_index===2));
    assert.ok(captured.every(o=>!Object.hasOwn(o,"post_only")));
    const over=await call({action:"order",ticker:"KXBTC15M-26NOV281715-15",outcome:"YES",count:80},"POST",auth);
    assert.equal(over.statusCode,409);
    assert.equal(over.body.error,"BUDGET_EXCEEDED");
    assert.equal(captured.length,2);
  }finally {global.Date=RealDate;}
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

test("Order rejection codes are preserved, duplicate and uncertain responses are not called rejected",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="x";
  const RealDate=global.Date;
  const fixed=RealDate.parse("2026-11-28T17:07:00-05:00");
  global.Date=class extends RealDate {
    constructor(...args){if(args.length)super(...args);else super(fixed);}
    static now(){return fixed;}
  };
  try {
    const login=await call({action:"start_session",password:"x"});
    let upstream={status:400,body:{error:{code:"invalid_order",details:"post_only incompatible"}}};
    global.fetch=async(url,opts)=>{
      if(url.endsWith("/markets/KXBTC15M-26NOV281715-15"))
        return {ok:true,json:async()=>({market:{status:"active",exchange_index:2,close_time:new RealDate(fixed+8*60000).toISOString()}})};
      if(url.endsWith("/portfolio/balance")||url.endsWith("/portfolio/balance?exchange_index=2"))
        return {ok:true,json:async()=>({balance:21000,portfolio_value:0})};
      if(url.endsWith("/portfolio/events/orders")&&opts.method==="POST")
        return {ok:false,status:upstream.status,headers:{get:name=>name==="Retry-After"?"7":null},json:async()=>upstream.body};
      throw Error("unexpected API call");
    };
    const auth={authorization:"Bearer "+login.body.sessionToken};
    const order={action:"order",ticker:"KXBTC15M-26NOV281715-15",outcome:"NO",count:10};
    const rejected=await call(order,"POST",auth);
    assert.equal(rejected.statusCode,400);
    assert.equal(rejected.body.error,"KALSHI_ORDER_REJECTED_400_INVALID_ORDER_DETAIL_POST_ONLY");
    upstream={status:409,body:{code:"order_already_exists"}};
    const duplicate=await call(order,"POST",auth);
    assert.equal(duplicate.statusCode,502);
    assert.equal(duplicate.body.error,"KALSHI_ORDER_UNKNOWN_409_ORDER_ALREADY_EXISTS");
    upstream={status:503,body:{error:{code:"service_unavailable"}}};
    const unknown=await call(order,"POST",auth);
    assert.equal(unknown.statusCode,502);
    assert.equal(unknown.body.error,"KALSHI_ORDER_UNKNOWN_503_SERVICE_UNAVAILABLE");
    upstream={status:429,body:{error:{code:"rate_limited"}}};
    const limited=await call(order,"POST",auth);
    assert.equal(limited.statusCode,429);
    assert.equal(limited.body.error,"KALSHI_ORDER_REJECTED_429_RATE_LIMITED");
    assert.equal(limited.headers["Retry-After"],"7");
    const noAuth=await call({action:"stream",ticker:order.ticker});
    assert.equal(noAuth.statusCode,403);
    assert.equal(noAuth.body.error,"TRADING_PASSWORD_REQUIRED");
  }finally{global.Date=RealDate;}
}));

test("prepared execution makes only the order POST and rejects stale, altered or oversized permits",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="x";
  const RealDate=global.Date;
  const fixed=RealDate.parse("2026-11-28T17:07:00-05:00");
  let clock=fixed;
  global.Date=class extends RealDate {
    constructor(...args){if(args.length)super(...args);else super(clock);}
    static now(){return clock;}
  };
  try {
    const ticker="KXBTC15M-26NOV281715-15";
    const login=await call({action:"start_session",password:"x"});
    const auth={authorization:"Bearer "+login.body.sessionToken};
    const calls=[];
    global.fetch=async(url,opts)=>{
      calls.push(opts.method+" "+url);
      if(url.endsWith("/markets/"+ticker))return {ok:true,json:async()=>({market:{status:"active",exchange_index:2,close_time:new RealDate(fixed+8*60000).toISOString()}})};
      if(url.endsWith("/portfolio/balance")||url.endsWith("/portfolio/balance?exchange_index=2"))return {ok:true,json:async()=>({balance:21000,portfolio_value:0})};
      if(url.endsWith("/portfolio/events/orders")&&opts.method==="POST"){
        const o=JSON.parse(opts.body);
        assert.equal(o.price,"0.6900");
        assert.equal(o.exchange_index,2);
        assert.equal(o.time_in_force,"immediate_or_cancel");
        return {ok:true,json:async()=>({order_id:"id123456",fill_count:"0.00",remaining_count:"0.00"})};
      }
      throw Error("unexpected upstream call");
    };
    const p=await call({action:"prepare_order",ticker},"POST",auth);
    assert.equal(p.statusCode,200);
    assert.equal(p.body.maxCount,79);
    assert.equal(calls.length,3);
    assert.equal(p.body.exchangeIndex,2);
    assert.equal(p.body.exchangeCashCents,21000);
    calls.length=0;
    const order={action:"order",ticker,outcome:"YES",count:79,permit:p.body.permit};
    for(const bad of [{...order,count:80},{...order,ticker:"KXBTC15M-other"},{...order,permit:"x."+p.body.permit.split(".")[1]}]){
      const r=await call(bad,"POST",auth);
      assert.equal(r.statusCode,409);
      assert.equal(r.body.error,"PREPARED_ORDER_INVALID");
    }
    const second=await call({action:"start_session",password:"x"});
    const other=await call(order,"POST",{authorization:"Bearer "+second.body.sessionToken});
    assert.equal(other.statusCode,409);
    assert.equal(calls.length,0);
    const r=await call(order,"POST",auth);
    assert.equal(r.statusCode,200,JSON.stringify(r.body));
    assert.equal(calls.length,1);
    assert.match(calls[0],/^POST .*portfolio\/events\/orders$/);
    assert.equal(r.body.timing.bridgePrepMs,0);
    clock+=31000;
    const expired=await call(order,"POST",auth);
    assert.equal(expired.statusCode,409);
    assert.equal(calls.length,1);
  }finally{global.Date=RealDate;}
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

test("Market shard cash, not aggregate cash, limits prepared and direct orders",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  process.env.PASSWORD="test";
  const RealDate=global.Date;
  const fixed=RealDate.parse("2026-11-28T17:07:00-05:00");
  global.Date=class extends RealDate {
    constructor(...args){if(args.length)super(...args);else super(fixed);}
    static now(){return fixed;}
  };
  try {
    const ticker="KXBTC15M-26NOV281715-15";
    const login=await call({action:"start_session",password:"test"});
    const auth={authorization:"Bearer "+login.body.sessionToken};
    let local=0,index=2,posts=0,aggregateReadAt=0;
    global.fetch=async(url,opts)=>{
      if(url.endsWith("/markets/"+ticker))
        return {ok:true,json:async()=>({market:{status:"active",exchange_index:index,close_time:new RealDate(fixed+8*60000).toISOString()}})};
      if(url.endsWith("/portfolio/balance")){
        aggregateReadAt=performance.now();
        return {ok:true,json:async()=>({balance:18500,portfolio_value:0})};
      }
      if(url.endsWith("/portfolio/balance?exchange_index=2")){
        assert.ok(performance.now()-aggregateReadAt>=1000,"balance calls must not burst");
        return {ok:true,json:async()=>({balance:local,portfolio_value:0})};
      }
      if(url.endsWith("/portfolio/events/orders")&&opts.method==="POST"){
        posts++;
        const o=JSON.parse(opts.body);
        assert.equal(o.exchange_index,2);
        assert.equal(o.count,"12.00");
        return {ok:true,json:async()=>({order_id:"id123456",fill_count:"0.00",remaining_count:"0.00"})};
      }
      throw Error("unexpected request");
    };
    const request={action:"prepare_order",ticker};
    const p=await call(request,"POST",auth);
    assert.equal(p.statusCode,200);
    assert.equal(p.body.equityCents,18500);
    assert.equal(p.body.exchangeCashCents,0);
    assert.equal(p.body.maxCount,0);
    const order={action:"order",ticker,outcome:"YES",count:70};
    assert.equal((await call({...order,permit:p.body.permit},"POST",auth)).body.error,"PREPARED_ORDER_INVALID");
    assert.equal((await call(order,"POST",auth)).body.error,"BUDGET_EXCEEDED");
    assert.equal(posts,0);
    local=1000;
    const q=await call(request,"POST",auth);
    assert.equal(q.statusCode,200);
    assert.equal(q.body.maxCount,12);
    assert.equal(q.body.budgetCents,1000);
    assert.equal((await call({...order,count:13,permit:q.body.permit},"POST",auth)).body.error,"PREPARED_ORDER_INVALID");
    assert.equal((await call({...order,count:12,permit:q.body.permit},"POST",auth)).statusCode,200);
    assert.equal(posts,1);
    index=undefined;
    assert.equal((await call(request,"POST",auth)).body.error,"KALSHI_MARKET_EXCHANGE_UNKNOWN");
    assert.equal(posts,1);
  }finally{global.Date=RealDate;}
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
