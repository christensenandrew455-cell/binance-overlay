const test = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const handler = require("../api/kalshi.js");

async function call(body = {}, method = "POST") {
  const out = {statusCode:200,body:null,headers:{}};
  const res = {
    setHeader(key,value) {out.headers[key]=value;return this;},
    status(code) {out.statusCode=code;return this;},
    json(value) {out.body=value;return this;}
  };
  await handler({method,body:JSON.stringify(body),headers:{}},res);
  return out;
}

function withCreds(fn) {
  const orig={id:process.env.KALSHI_API_ID,key:process.env.KALSHI_API_KEY,
    owner:process.env.KALSHI_OWNER_ACCESS_CODE,binance:process.env.BINANCE_API_KEY,
    fetch:global.fetch};
  return Promise.resolve().then(fn).finally(()=>{
    global.fetch=orig.fetch;
    for(const [k,v] of [["KALSHI_API_ID",orig.id],["KALSHI_API_KEY",orig.key],
      ["KALSHI_OWNER_ACCESS_CODE",orig.owner],["BINANCE_API_KEY",orig.binance]]){
      if(v===undefined)delete process.env[k];else process.env[k]=v;
    }
  });
}

test("Only Kalshi ID and key are required for live balance",()=>withCreds(async()=>{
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
  const response=await call({action:"balance"});
  assert.equal(response.statusCode,200);
  assert.deepEqual(response.body,{equityCents:16300,cashCents:15300});
  delete process.env.KALSHI_API_KEY;
  const missing=await call({action:"balance"});
  assert.equal(missing.statusCode,503);
  assert.equal(missing.body.error,"KALSHI_NOT_CONFIGURED");
}));

test("Kalshi key formats and invalid key error",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  const pem=privateKey.export({format:"pem",type:"pkcs8"});
  const der=privateKey.export({format:"der",type:"pkcs8"}).toString("base64");
  process.env.KALSHI_API_ID="test-key";
  global.fetch=async()=>({ok:true,json:async()=>({balance:12000,portfolio_value:0})});
  for(const variant of [pem,JSON.stringify(pem),pem.replace(/\n/g,"\\n"),der]){
    process.env.KALSHI_API_KEY=variant;
    const r=await call({action:"balance"});
    assert.equal(r.statusCode,200,variant.slice(0,12));
    assert.equal(r.body.equityCents,12000);
  }
  process.env.KALSHI_API_KEY="not a private key";
  const failed=await call({action:"balance"});
  assert.equal(failed.statusCode,503);
  assert.equal(failed.body.error,"KALSHI_PRIVATE_KEY_FORMAT_INVALID");
}));

test("Orders preserve original risk limits and two-decimal contract counts",()=>withCreds(async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  process.env.KALSHI_API_ID="test-id";
  process.env.KALSHI_API_KEY=privateKey.export({format:"pem",type:"pkcs8"});
  let order=null;
  global.fetch=async(url,opts)=>{
    if(url.includes("/markets/")&&url.endsWith("/orderbook"))
      return {ok:true,json:async()=>({orderbook_fp:{
        no_dollars:[["0.4000","50.00"]],yes_dollars:[["0.4000","50.00"]]}})};
    if(url.includes("/markets/"))
      return {ok:true,json:async()=>({market:{status:"active",
        close_time:new Date(Date.now()+9.5*60*1000).toISOString()}})};
    if(url.endsWith("/portfolio/balance"))
      return {ok:true,json:async()=>({balance:20000,portfolio_value:0})};
    if(url.endsWith("/portfolio/events/orders")){
      order=JSON.parse(opts.body);
      return {ok:true,json:async()=>({order_id:"test-order",fill_count:"3.00"})};
    }
    throw Error("Unexpected endpoint");
  };
  const hour=Number(new Intl.DateTimeFormat("en-US",
    {timeZone:"America/New_York",hour:"2-digit",hourCycle:"h23"}).format(new Date()));
  const allowed=(hour>=10&&hour<13)||(hour>=17&&hour<19);
  for(const outcome of ["YES","NO"]){
    order=null;
    const r=await call({action:"order",ticker:"KXBTC15M-26NOV281200-00",outcome,count:3});
    if(allowed){
      assert.equal(r.statusCode,200);
      assert.equal(order.count,"3.00");
      assert.equal(order.price,outcome==="YES"?"0.6000":"0.4000");
      assert.equal(order.side,outcome==="YES"?"bid":"ask");
    }else{
      assert.equal(r.statusCode,409);
      assert.equal(r.body.error,"OUTSIDE_TRADE_WINDOW");
      assert.equal(order,null);
    }
  }
  const tooLarge=await call({action:"order",ticker:"KXBTC15M-26NOV281200-00",
    outcome:"YES",count:1001});
  assert.equal(tooLarge.statusCode,400);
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
