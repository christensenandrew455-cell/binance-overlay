const test=require("node:test");
const assert=require("node:assert/strict");
const crypto=require("node:crypto");
const handler=require("../api/kalshi.js");

async function call(body={},headers={}) {
  const out={statusCode:200,body:null,headers:{}};
  const res={
    setHeader(key,value){out.headers[key]=value;return this},
    status(statusCode){out.statusCode=statusCode;return this},
    json(value){out.body=value;return this}
  };
  await handler({method:"POST",body:JSON.stringify(body),headers},res);
  return out;
}
const sign=(code,body,ts=Date.now().toString())=>{
  const raw=JSON.stringify(body);
  const digest=crypto.createHash("sha256").update(raw).digest("hex");
  const message=[ts,"POST","/api/kalshi",digest].join("\n");
  const signature=crypto.createHmac("sha256",Buffer.from(code,"utf8"))
    .update(message).digest("base64");
  return {"x-trader-timestamp":ts,"x-trader-signature":signature};
};

test("access is denied when permanent owner code is not configured",async()=>{
  const old=process.env.KALSHI_OWNER_ACCESS_CODE;
  delete process.env.KALSHI_OWNER_ACCESS_CODE;
  try {
    const response=await call({action:"balance"});
    assert.equal(response.statusCode,503);
    assert.equal(response.body.error,"OWNER_ACCESS_NOT_CONFIGURED");
  } finally {
    if(old===undefined)delete process.env.KALSHI_OWNER_ACCESS_CODE;
    else process.env.KALSHI_OWNER_ACCESS_CODE=old;
  }
});

test("owner password has no minimum or maximum character limit",async()=>{
  const original=process.env.KALSHI_OWNER_ACCESS_CODE;
  try{
    for(const password of ["x","a".repeat(5000),"  a  ","π"]){
      process.env.KALSHI_OWNER_ACCESS_CODE=password;
      const body={action:"check_auth"};
      const good=await call(body,sign(password,body));
      assert.equal(good.statusCode,200,"Accepted exact password");
      const bad=await call(body,sign(password+"!",body));
      assert.equal(bad.statusCode,401,"Rejected a nonmatching password");
    }
    process.env.KALSHI_OWNER_ACCESS_CODE="";
    const blank=await call({action:"check_auth"},sign("",{action:"check_auth"}));
    assert.equal(blank.statusCode,503,"Empty Vercel password must not enable trading");
  }finally{
    if(original===undefined)delete process.env.KALSHI_OWNER_ACCESS_CODE;
    else process.env.KALSHI_OWNER_ACCESS_CODE=original;
  }
});

test("permanent owner code is used for EVERY request and never exposed",async()=>{
  const oldCode=process.env.KALSHI_OWNER_ACCESS_CODE;
  const oldId=process.env.KALSHI_API_ID;
  const oldPem=process.env.KALSHI_API_KEY;
  const code="test-PERSISTENT-Owner×Access÷Private-2026";
  try{
    process.env.KALSHI_OWNER_ACCESS_CODE=code;
    delete process.env.KALSHI_API_ID;
    delete process.env.KALSHI_API_KEY;
    const healthBody={action:"check_auth"};
    const healthy=await call(healthBody,sign(code,healthBody));
    assert.equal(healthy.statusCode,200);
    assert.equal(healthy.body.authenticated,true);
    assert.equal(JSON.stringify(healthy.body).includes(code),false);
    const body={action:"balance"};
    for(let attempt=0;attempt<2;attempt++){
      const ok=await call(body,sign(code,body));
      assert.equal(ok.statusCode,503); // Authorized, but Kalshi credentials absent.
      assert.equal(ok.body.error,"KALSHI_NOT_CONFIGURED");
      assert.equal(JSON.stringify(ok.body).includes(code),false);
    }
    const wrong=await call(body,sign("different-test-owner-key-123456",body));
    assert.equal(wrong.statusCode,401);
    const changed=await call({action:"order",count:1},sign(code,body));
    assert.equal(changed.statusCode,401);
    const stale=await call(body,sign(code,body,(Date.now()-120000).toString()));
    assert.equal(stale.statusCode,401);
    const empty=await call(body);
    assert.equal(empty.statusCode,401);
  }finally{
    if(oldCode===undefined)delete process.env.KALSHI_OWNER_ACCESS_CODE;
    else process.env.KALSHI_OWNER_ACCESS_CODE=oldCode;
    if(oldId===undefined)delete process.env.KALSHI_API_ID;
    else process.env.KALSHI_API_ID=oldId;
    if(oldPem===undefined)delete process.env.KALSHI_API_KEY;
    else process.env.KALSHI_API_KEY=oldPem;
  }
});

test("private key can be read from normal, escaped, JSON-quoted or base64 Vercel envs",async()=>{
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  const pem=privateKey.export({format:"pem",type:"pkcs8"});
  const der=privateKey.export({format:"der",type:"pkcs8"}).toString("base64");
  const code="test-owner-security-code-unicode-÷×-2026";
  const originals={
    key:process.env.KALSHI_OWNER_ACCESS_CODE,
    id:process.env.KALSHI_API_ID,
    pem:process.env.KALSHI_API_KEY,
    fetch:global.fetch
  };
  try{
    process.env.KALSHI_OWNER_ACCESS_CODE=code;
    process.env.KALSHI_API_ID="fake-test-key-id";
    global.fetch=async () => ({ok:true,json:async()=>({balance:12000,portfolio_value:0})});
    for(const variant of [pem,JSON.stringify(pem),pem.replace(/\n/g,"\\n"),der]){
      process.env.KALSHI_API_KEY=variant;
      const body={action:"balance"};
      const response=await call(body,sign(code,body));
      assert.equal(response.statusCode,200,variant.slice(0,12));
      assert.equal(response.body.equityCents,12000);
    }
    process.env.KALSHI_API_KEY="this is not a private key";
    const body={action:"balance"};
    const failed=await call(body,sign(code,body));
    assert.equal(failed.statusCode,503);
    assert.equal(failed.body.error,"KALSHI_PRIVATE_KEY_FORMAT_INVALID");
  }finally{
    global.fetch=originals.fetch;
    for(const [key,value] of [
      ["KALSHI_OWNER_ACCESS_CODE",originals.key],
      ["KALSHI_API_ID",originals.id],
      ["KALSHI_API_KEY",originals.pem]]){
        if(value===undefined)delete process.env[key];else process.env[key]=value;
      }
  }
});

test("V2 orders use fixed-point contract counts and preserve direction",async()=>{
  const originals={code:process.env.KALSHI_OWNER_ACCESS_CODE,
    id:process.env.KALSHI_API_ID,key:process.env.KALSHI_API_KEY,fetch:global.fetch};
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  const code="test-v2-fixed-point-bridge-signature-2026";
  let recorded;
  try{
    process.env.KALSHI_OWNER_ACCESS_CODE=code;
    process.env.KALSHI_API_ID="test-api-id";
    process.env.KALSHI_API_KEY=privateKey.export({type:"pkcs8",format:"pem"});
    global.fetch=async (url,opts)=>{
      if(url.includes("/markets/")&&url.endsWith("/orderbook"))
        return {ok:true,json:async()=>({orderbook_fp:{no_dollars:[["0.4000","50.00"]],
          yes_dollars:[["0.4000","50.00"]]}})};
      if(url.includes("/markets/"))
        return {ok:true,json:async()=>({market:{status:"active",close_time:
          new Date(Date.now()+9.5*60*1000).toISOString()}})};
      if(url.endsWith("/portfolio/balance"))
        return {ok:true,json:async()=>({balance:20000,portfolio_value:0})};
      if(url.endsWith("/portfolio/events/orders")){
        recorded=JSON.parse(opts.body);
        return {ok:true,json:async()=>({order_id:"test-order-1",fill_count:"3.00",
          remaining_count:"0.00"})};
      }
      throw Error("Unexpected request: "+url);
    };
    const nowET=Number(new Intl.DateTimeFormat("en-US",
      {timeZone:"America/New_York",hour:"2-digit",hourCycle:"h23"}).format(new Date()));
    const allowed=(nowET>=10&&nowET<13)||(nowET>=17&&nowET<19);
    for(const outcome of ["YES","NO"]){
      recorded=null;
      const body={action:"order",ticker:"KXBTC15M-26NOV281200-00",outcome,count:3};
      const response=await call(body,sign(code,body));
      if(allowed){
        assert.equal(response.statusCode,200);
        assert.equal(recorded.count,"3.00");
        assert.equal(recorded.price,outcome==="YES"?"0.6000":"0.4000");
        assert.equal(recorded.side,outcome==="YES"?"bid":"ask");
      }else {
        assert.equal(response.statusCode,409);
        assert.equal(response.body.error,"OUTSIDE_TRADE_WINDOW");
        assert.equal(recorded,null);
      }
    }
  }finally{
    global.fetch=originals.fetch;
    for(const [name,value] of [["KALSHI_OWNER_ACCESS_CODE",originals.code],
      ["KALSHI_API_ID",originals.id],["KALSHI_API_KEY",originals.key]]){
      if(value===undefined)delete process.env[name];else process.env[name]=value;
    }
  }
});

test("open-market lookup accepts active status returned by Kalshi",async()=>{
  const originals={code:process.env.KALSHI_OWNER_ACCESS_CODE,
    id:process.env.KALSHI_API_ID,key:process.env.KALSHI_API_KEY,fetch:global.fetch};
  const {privateKey}=crypto.generateKeyPairSync("rsa",{modulusLength:2048});
  const code="test-kalshi-market-lifecycle-password-2026";
  const ticker="KXBTC15M-26NOV281200-00";
  try{
    process.env.KALSHI_OWNER_ACCESS_CODE=code;
    process.env.KALSHI_API_ID="test-key";
    process.env.KALSHI_API_KEY=privateKey.export({type:"pkcs8",format:"pem"});
    global.fetch=async url=>{
      assert.ok(url.includes("/markets?series_ticker=KXBTC15M&status=open"));
      return {ok:true,json:async()=>({markets:[{ticker,status:"active",
        close_time:new Date(Date.now()+6*60*1000).toISOString()}]})};
    };
    const body={action:"current_market"};
    const response=await call(body,sign(code,body));
    assert.equal(response.statusCode,200);
    assert.equal(response.body.market.ticker,ticker);
    assert.equal(response.body.market.status,"active");
  }finally{
    global.fetch=originals.fetch;
    for(const [name,value] of [["KALSHI_OWNER_ACCESS_CODE",originals.code],
      ["KALSHI_API_ID",originals.id],["KALSHI_API_KEY",originals.key]]){
      if(value===undefined)delete process.env[name];else process.env[name]=value;
    }
  }
});
