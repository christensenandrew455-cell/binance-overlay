// Kalshi-only Vercel bridge. Private API credentials remain server-side.
// Public compatibility bridge: public market reads need no password.
// Balance, real-money orders and fill history require a password-authorized Start session.
const crypto = require("node:crypto");
const {validEntryWindow}=require("../lib/kalshi-range-schedule");
const {startSession,startHistorySession,authenticate,refreshSession} = require("./device-auth");
const ORIGIN = "https://external-api.kalshi.com/trade-api/v2";
const SERIES = "KXBTC15M";
const patternSchedule=require("../lib/kalshi-pattern-schedule");
try{const {Agent,setGlobalDispatcher}=require("undici");
  setGlobalDispatcher(new Agent({keepAliveTimeout:60000,keepAliveMaxTimeout:60000,connections:8}));
}catch{/* runtime without undici module: default fetch pooling applies */}
// Hard maximum below 70 cents, enforced at matching with an IOC limit order.
const MAX_ENTRY_CENTS = 69;
const FEE_RESERVE_CENTS = 10;
const PREPARED_TTL_MS = 30000;
function permitMac(data,req) {
  // Bind the short-lived permit to the authenticated Start session
  // CHAIN (scope+authAt via sessionHash), not the exact token: the
  // session refreshes in-chain (authAt preserved), and a proof issued
  // before a refresh must still verify after it. Live 2027-01-02
  // 07:41 ET: refresh + stream disconnect + re-arm with the
  // pre-refresh market proof MAC-mismatched, server 409
  // PATTERN_NOT_MATCHED, phone stopped the whole run. A proof from a
  // different chain (different authAt) still fails. Unparseable
  // tokens fall back to exact-token binding.
  const chain=require("../lib/kalshi-disarm").sessionHash(req);
  const binding=chain?"chain:"+chain:String(req.headers?.authorization??req.headers?.Authorization);
  return crypto.createHmac("sha256",process.env.PASSWORD).update("kalshi-prepared-v1\0").update(binding).update("\0").update(data).digest();
}
function issuePermit(req,claims) {
  const data=Buffer.from(JSON.stringify(claims)).toString("base64url");
  return data+"."+permitMac(data,req).toString("base64url");
}
function readPermit(req,token,ticker,count) {
  if(typeof token!=="string"||token.length>2048)return null;
  const parts=token.split(".");
  if(parts.length!==2||parts.some(p=>!p||!/^[A-Za-z0-9_-]+$/.test(p)))return null;
  const mac=Buffer.from(parts[1],"base64url"), expected=permitMac(parts[0],req);
  if(mac.length!==expected.length||!crypto.timingSafeEqual(mac,expected))return null;
  try {
    const p=JSON.parse(Buffer.from(parts[0],"base64url").toString());
    if(p.ticker!==ticker||!Number.isSafeInteger(p.expiresAt)||p.expiresAt<=Date.now()||p.expiresAt>Date.now()+PREPARED_TTL_MS||!Number.isSafeInteger(p.maxCount)||count>p.maxCount||!Number.isSafeInteger(p.exchangeIndex)||p.exchangeIndex<0)return null;
    return p;
  }catch{return null;}
}
// Signed pattern observations and receipts are scoped to the authenticated session.
function patternProof(req,kind,payload){
  return issuePermit(req,{kind,...payload});
}
function readPatternProof(req,token,kind){
  if(typeof token!=="string"||token.length>8192)return null;
  const parts=token.split(".");
  if(parts.length!==2||parts.some(p=>!p||!/^[A-Za-z0-9_-]+$/.test(p)))return null;
  const mac=Buffer.from(parts[1],"base64url"),expected=permitMac(parts[0],req);
  if(mac.length!==expected.length||!crypto.timingSafeEqual(mac,expected))return null;
  try {const p=JSON.parse(Buffer.from(parts[0],"base64url").toString());return p.kind===kind?p:null;}catch{return null;}
}
function patternExecutionEnabled(){
  // Remain disabled by default; do not set before client build and sandbox review.
  return process.env.KALSHI_PATTERN_LIVE_ENABLED==="true";
}
function reject(res, status, error) {
  res.status(status).json({error});
}
function readKalshiPrivateKey(input) {
  if (typeof input!=="string") throw new Error("NOT_STRING");
  let value=input.trim();
  // Support common serialization of the same key; never log input or parser errors.
  for(let i=0;i<4;i++){
    if(value.startsWith('"') && value.endsWith('"')){
      const parsed=JSON.parse(value);
      if(typeof parsed!=="string")throw new Error("NOT_PEM_STRING");
      value=parsed.trim();
    }else if(value.startsWith("'") && value.endsWith("'")){
      value=value.slice(1,-1).trim();
    }else if(value.startsWith("{") && value.endsWith("}")){
      const obj=JSON.parse(value);
      const v=obj.privateKey??obj.private_key??obj.pem;
      if(typeof v!=="string")throw new Error("NO_PRIVATE_KEY_IN_JSON");
      value=v.trim();
    }else break;
  }
  function parsePem(text){
    text=text.replace(/\\r\\n/g,"\n").replace(/\\n/g,"\n")
      .replace(/\\r/g,"\n").replace(/\r\n/g,"\n").replace(/\r/g,"\n").trim();
    const match=text.match(/^-----BEGIN (RSA PRIVATE KEY|PRIVATE KEY|EC PRIVATE KEY)-----([\s\S]*?)-----END \1-----$/);
    if(!match)return null;
    const encoded=match[2].replace(/\s/g,"");
    if(!/^[A-Za-z0-9+/]+={0,2}$/.test(encoded))throw new Error("PEM_BASE64_INVALID");
    const normalized="-----BEGIN "+match[1]+"-----\n"+encoded.match(/.{1,64}/g).join("\n")+"\n-----END "+match[1]+"-----\n";
    return crypto.createPrivateKey(normalized);
  }
  const pem=parsePem(value);
  if(pem)return pem;
  // Accept base64 of the entire PEM file, raw DER, and wrapped base64.
  const encoded=value.replace(/\s/g,"");
  if(/^[A-Za-z0-9+/_-]{80,}={0,2}$/.test(encoded)){
    const bytes=Buffer.from(encoded.replace(/-/g,"+").replace(/_/g,"/"),"base64");
    const wrappedPem=parsePem(bytes.toString("utf8"));
    if(wrappedPem)return wrappedPem;
    for(const type of ["pkcs8","pkcs1","sec1"]){
      try {return crypto.createPrivateKey({key:bytes,format:"der",type});}
      catch {/* Try another private-key encoding. */}
    }
  }
  throw new Error("NOT_PRIVATE_PEM_OR_PKCS8");
}
// Fixed categories only: never print key bytes, IDs, passwords, or raw crypto errors.
function keyFormatCategory(input) {
  if(typeof input!=="string"||!input.trim())return "MISSING";
  let v=input.trim();
  if(/^[A-Za-z0-9_-]{8}-[A-Za-z0-9_-]{4}-[A-Za-z0-9_-]{4}-[A-Za-z0-9_-]{4}-[A-Za-z0-9_-]{12}$/.test(v))return "LOOKS_LIKE_KEY_ID";
  if(/-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED )?PRIVATE KEY-----/.test(v)){
    if(/-----BEGIN ENCRYPTED PRIVATE KEY-----/.test(v))return "ENCRYPTED_PEM";
    if(!/-----END (?:RSA |EC |OPENSSH )?PRIVATE KEY-----/.test(v))return "MISSING_PEM_END";
    return "PEM_PRESENT_BUT_UNREADABLE";
  }
  if(/-----BEGIN (?:RSA )?PUBLIC KEY-----/.test(v))return "PUBLIC_KEY_NOT_PRIVATE";
  if(/^(?:KALSHI_API_KEY\s*=|file:|\/|[A-Za-z]:\\)/.test(v))return "ASSIGNMENT_OR_FILE_PATH";
  if(/^[A-Za-z0-9+/_=\s-]{80,}$/.test(v))return "BASE64_UNREADABLE";
  if(v.startsWith("{")||v.startsWith('"')||v.startsWith("'"))return "WRAPPER_UNREADABLE";
  return "UNRECOGNIZED_FORMAT";
}
function credentialDiagnostic() {
  const id=process.env.KALSHI_API_ID?.trim();
  const pem=process.env.KALSHI_API_KEY;
  let key="MISSING";
  if(pem) {
    try {
      const parsed=readKalshiPrivateKey(pem);
      key=parsed.asymmetricKeyType==="rsa"?"RSA_OK":
        parsed.asymmetricKeyType==="ed25519"?"ED25519_OK":"UNSUPPORTED_KEY_TYPE";
    }catch {key=keyFormatCategory(pem);}
  }
  const password=process.env.PASSWORD;
  console.info("KALSHI_CREDENTIAL_DIAGNOSTIC",JSON.stringify({
    key, idConfigured:Boolean(id), passwordConfigured:Boolean(password),
    passwordHasOuterWhitespace:typeof password==="string"&&password!==password.trim()
  }));
}
let credentialCache=null;
function kalshiCredentials() {
  const id = process.env.KALSHI_API_ID?.trim();
  const pem = process.env.KALSHI_API_KEY;
  if(credentialCache&&credentialCache.id===id&&credentialCache.pem===pem)
    return credentialCache.value;
  if (!id || !pem) throw Object.assign(new Error("KALSHI_NOT_CONFIGURED"),{status:503});
  let privateKey;
  try {
    privateKey=readKalshiPrivateKey(pem);
  } catch {
    console.warn("KALSHI_PRIVATE_KEY_DIAGNOSTIC",keyFormatCategory(pem));
    throw Object.assign(new Error("KALSHI_PRIVATE_KEY_FORMAT_INVALID"),{status:503});
  }
  const value={id,privateKey};
  credentialCache={id,pem,value};
  return value;
}
function wsAuthHeaders() {
  const {id,privateKey}=kalshiCredentials();
  const ts=Date.now().toString();
  const signature=crypto.sign(privateKey.asymmetricKeyType==="ed25519"?null:"sha256",
    Buffer.from(ts+"GET"+"/trade-api/ws/v2"),{
      key:privateKey,
      ...(privateKey.asymmetricKeyType==="rsa"?{
        padding:crypto.constants.RSA_PKCS1_PSS_PADDING,saltLength:32
      }:{})
    }).toString("base64");
  return {"KALSHI-ACCESS-KEY":id,"KALSHI-ACCESS-TIMESTAMP":ts,
    "KALSHI-ACCESS-SIGNATURE":signature};
}
const {pacePortfolio}=require("../lib/kalshi-portfolio-pacer");
function kalshi(method,path,body,history=false){
  if(method==="GET"&&path.startsWith("/portfolio/"))
    return pacePortfolio(()=>kalshiRaw(method,path,body,history));
  return kalshiRaw(method,path,body,history);
}
async function kalshiRaw(method,path,body,history=false) {
  const {id,privateKey}=kalshiCredentials();
  const ts=Date.now().toString();
  const payload=Buffer.from(ts+method+"/trade-api/v2"+path.split("?")[0]);
  const signature=crypto.sign(privateKey.asymmetricKeyType==="ed25519"?null:"sha256",payload,{
    key:privateKey,
    ...(privateKey.asymmetricKeyType==="rsa" ? {
      padding:crypto.constants.RSA_PKCS1_PSS_PADDING,saltLength:32
    }:{})
  }).toString("base64");
  let response;
  try{
    response=await fetch(ORIGIN+path,{
      method,
      headers:{
        "KALSHI-ACCESS-KEY":id,
        "KALSHI-ACCESS-TIMESTAMP":ts,
        "KALSHI-ACCESS-SIGNATURE":signature,
        "content-type":"application/json"
      },
      body:body?JSON.stringify(body):undefined,
      signal:AbortSignal.timeout(history?25000:6500)
    });
  }catch{
    // Timeout/network failure: an order POST may or may not have landed,
    // so it is unknown, never a generic 500. Reads are simply unavailable.
    if(method==="POST" && path==="/portfolio/events/orders")
      throw Object.assign(new Error("KALSHI_ORDER_UNKNOWN_NETWORK"),{status:502});
    throw Object.assign(new Error("KALSHI_UPSTREAM_UNAVAILABLE"),{status:502});
  }
  if (!response.ok) {
    // For the order POST only, expose a bounded machine-readable rejection code.
    // Never relay arbitrary upstream bodies, credentials, or headers.
    if(method==="POST" && path==="/portfolio/events/orders") {
      let code="UNKNOWN",hint="";
      try {
        const parsed=await response.json();
        const raw=parsed?.error?.code ?? parsed?.code;
        if(typeof raw==="string" && /^[A-Za-z0-9_']{1,64}$/.test(raw))
          code=raw.toUpperCase().replace(/'/g,"_");
        // Only classify known field names from details, never return arbitrary text.
        const detail=String(parsed?.error?.details ?? parsed?.details ?? "").toLowerCase();
        const fields=[["post_only","POST_ONLY"],["post only","POST_ONLY"],["expiration_time","EXPIRATION"],
          ["reduce_only","REDUCE_ONLY"],["client_order_id","CLIENT_ID"],["time_in_force","TIME_IN_FORCE"],
          ["exchange_index","EXCHANGE_INDEX"],["subaccount","SUBACCOUNT"],["price","PRICE"],["count","COUNT"]];
        const field=fields.find(([name])=>detail.includes(name));
        if(field)hint="_DETAIL_"+field[1];
      } catch {}
      const definite=[400,403,404,409,410,429].includes(response.status) &&
        code!=="ORDER_ALREADY_EXISTS" && !(response.status===409 && code==="UNKNOWN");
      if(definite){
        const rejected=Object.assign(new Error("KALSHI_ORDER_REJECTED_"+response.status+"_"+code+hint),{status:response.status});
        if(response.status===429){
          const retryAfter=Number(response.headers?.get?.("Retry-After"));
          rejected.retryAfter=Math.max(2,Math.min(3600,Math.ceil(Number.isFinite(retryAfter)?retryAfter:0)));
        }
        throw rejected;
      }
      throw Object.assign(new Error("KALSHI_ORDER_UNKNOWN_"+response.status+"_"+code+hint),{status:502});
    }
    if(response.status===429) {
      // Log only the endpoint category, no tickers, query values or credentials.
      const bucket=path.startsWith("/portfolio/balance")?"BALANCE":path.startsWith("/markets")?"MARKET":"OTHER";
      console.warn("KALSHI_RATE_LIMIT",bucket);
      const reset=Number(response.headers?.get?.("X-RateLimit-Reset"));
      const retryAfter=Number(response.headers?.get?.("Retry-After"));
      // X-RateLimit-Reset may be epoch seconds rather than a duration;
      // a duration above 1e9 seconds is impossible, so convert epochs
      // instead of imposing a capped one-hour cooldown.
      const resetDelay=Number.isFinite(reset)?(reset>1e9?reset-Date.now()/1000:reset):0;
      const delay=Math.max(resetDelay,Number.isFinite(retryAfter)?retryAfter:0);
      throw Object.assign(new Error("KALSHI_RATE_LIMITED"),{status:429,retryAfter:Math.max(2,Math.min(3600,Math.ceil(delay)))});
    }
    throw Object.assign(new Error("KALSHI_UPSTREAM_HTTP_"+response.status),{status:history?response.status:502});
  }
  try{return await response.json();}
  catch{
    if(method==="POST" && path==="/portfolio/events/orders")
      throw Object.assign(new Error("KALSHI_ORDER_UNKNOWN_INVALID_RESPONSE"),{status:502});
    throw Object.assign(new Error("KALSHI_UPSTREAM_INVALID_RESPONSE"),{status:502});
  }
}
function validateTicker(s) {
  return typeof s==="string" && /^KXBTC15M-[A-Za-z0-9-]+$/.test(s);
}
function quote(book,outcome) {
  const levels=book.orderbook_fp?.[outcome==="YES"?"no_dollars":"yes_dollars"];
  if (!Array.isArray(levels) || !levels.length) return null;
  const best=Math.max(...levels.map(x=>Number(x[0])).filter(x=>x>0&&x<1));
  return Number.isFinite(best) ? Math.round((1-best)*10000)/10000 : null;
}
function parseMarket(m) {
  const target=Number(m.floor_strike);
  return {ticker:m.ticker,close_time:m.close_time,status:m.status,
    result:m.result??null,
    floor_strike:Number.isFinite(target)&&target>0?target:null};
}
function marketClaim(m){
  const target=Number(m.floor_strike);
  return {ticker:m.ticker,closeTime:m.close_time,
    exchangeIndex:m.exchange_index,
    targetUsd:Number.isFinite(target)&&target>0?target:null};
}
function clientOrderId(ticker) {
  const hex=crypto.createHash("sha256").update("kalshi-phone:"+ticker).digest("hex");
  return [hex.slice(0,8),hex.slice(8,12),"4"+hex.slice(13,16),
    "8"+hex.slice(17,20),hex.slice(20,32)].join("-");
}
async function funds(exchangeIndex){
  const path="/portfolio/balance"+(exchangeIndex===undefined?"":"?exchange_index="+exchangeIndex);
  const r=await kalshi("GET",path);
  const cash=Number(r.balance);
  const holdings=Number(r.portfolio_value??0);
  if (!Number.isSafeInteger(cash)||!Number.isSafeInteger(holdings)||
      cash<0||holdings<0) throw Object.assign(new Error("KALSHI_BALANCE_RESPONSE_INVALID"),{status:503});
  return {equityCents:cash+holdings,cashCents:cash};
}
// The market metadata, not a guessed category or the account total, identifies the shard.
async function marketFunds(market){
  const exchangeIndex=market?.exchange_index;
  if(!Number.isSafeInteger(exchangeIndex)||exchangeIndex<0)
    throw Object.assign(new Error("KALSHI_MARKET_EXCHANGE_UNKNOWN"),{status:503});
  // Kalshi balance has its own 1 request/sec bucket on Basic and Advanced,
  // with no burst allowance. Wait after the first response before the next read.
  // The Android client already serializes bridge REST calls. Do not delay writes.
  const total=await funds();
  await new Promise(resolve=>setTimeout(resolve,1100));
  const local=await funds(exchangeIndex);
  const budgetCents=Math.min(60000,Math.floor(total.equityCents*.30),total.cashCents,local.cashCents);
  const maxCount=Math.min(1000,Math.floor(budgetCents/(MAX_ENTRY_CENTS+FEE_RESERVE_CENTS)));
  return {...total,exchangeIndex,exchangeCashCents:local.cashCents,budgetCents,maxCount};
}
// Only fixed read-only paths are accepted; no arbitrary account/order endpoint proxy.
function historyPath(raw){
  if(typeof raw!=="string"||raw.length>6000||!raw.startsWith("/")||raw.includes("#"))return null;
  const [path,query="",...extra]=raw.split("?");
  if(extra.length)return null;
  const p=new URLSearchParams(query);
  if([...p.keys()].some(k=>p.getAll(k).length!==1))return null;
  const series=/^KX[A-Z0-9]{1,16}15M$/;
  const ticker=/^KX[A-Z0-9]{1,16}15M-[A-Z0-9-]{1,80}$/;
  const only=(keys)=>[...p.keys()].every(k=>keys.includes(k));
  const integer=(k)=>/^\d{1,12}$/.test(p.get(k)||"");
  if(path==="/series")return query==="category=Crypto"?raw:null;
  if(path==="/historical/cutoff")return query===""?path:null;
  if(path==="/markets"||path==="/historical/markets"){
    if(!only(["series_ticker","limit","min_close_ts","max_close_ts","cursor"])||
      !series.test(p.get("series_ticker")||"")||!integer("limit")||+p.get("limit")<1||+p.get("limit")>1000)return null;
    if(["min_close_ts","max_close_ts"].some(k=>p.has(k)&&!integer(k)))return null;
    return path+"?"+p.toString();
  }
  if(!only(["market_tickers","start_ts","end_ts","period_interval"])||
    !integer("start_ts")||!integer("end_ts")||p.get("period_interval")!=="1")return null;
  const span=(+p.get("end_ts")-+p.get("start_ts"))/60;
  if(span<=0||span>10000)return null;
  if(path==="/markets/candlesticks"){
    const tickers=(p.get("market_tickers")||"").split(",");
    if(tickers.length>100||tickers.some(t=>!ticker.test(t))||span*tickers.length>10000)return null;
  }else{
    const historical=path.match(/^\/historical\/markets\/([^/]+)\/candlesticks$/);
    const recent=path.match(/^\/series\/([^/]+)\/markets\/([^/]+)\/candlesticks$/);
    if(p.has("market_tickers")||span>15||!(historical&&ticker.test(historical[1])||recent&&series.test(recent[1])&&ticker.test(recent[2])&&recent[2].startsWith(recent[1]+"-")))return null;
  }
  return path+"?"+p.toString();
}
module.exports=async function handler(req,res){
  res.setHeader("Cache-Control","no-store");
  res.setHeader("X-Content-Type-Options","nosniff");
  res.setHeader("Access-Control-Allow-Origin","null");
  if(req.method==="GET" && req.query?.diagnostic==="1") {
    // No Kalshi request, no account information or credential status in response.
    // Detailed fixed-category output remains in project runtime logs.
    credentialDiagnostic();
    return res.status(200).json({ok:true,diagnosticVersion:"credentials-v1"});
  }
  if(req.method!=="POST")return reject(res,405,"METHOD_NOT_ALLOWED");
  try{
    const body = typeof req.body==="string" ? JSON.parse(req.body) : req.body;
    if(!body||typeof body!=="object")return reject(res,400,"INVALID_REQUEST");
    const action=body.action;
    if(action==="capabilities") return res.status(200).json({
      kalshiReadEnabled:true,
      serverTimeMs:Date.now(),
      patternClockVersion:"monotonic-server-clock-v1",
      scheduleVersion:"original-hours-v1",
      patternScheduleVersion:require("../lib/kalshi-deadzone").enabled()?require("../lib/kalshi-deadzone").VERSION:"deadzone-disabled",
      patternLiveExecutionEnabled:patternExecutionEnabled()&&require("../lib/kalshi-deadzone").enabled(),
      patternExitVersion:"off-minute-fok-entry-v1",
      patternRiskVersion:"fresh-balance-v1",
      patternDiscoveryVersion:"next-market-v1",
      patternStreamVersion:"btc-full-window-recording-v2",
      patternManagedCycleVersion:require("../lib/kalshi-deadzone").enabled()?require("../lib/kalshi-deadzone").VERSION:"deadzone-disabled",
      patternFastPreviewVersion:"server-prepared-read-only-v1",
      tradingEnabled:false, // legacy permanently disabled, leave-10 only
      reason:process.env.PASSWORD?"PASSWORD_START_AVAILABLE":"PASSWORD_NOT_CONFIGURED"
    });
    if(action==="start_session") return res.status(200).json({...startSession(body),serverTimeMs:Date.now()});
    // Auto-refresh while trading is active: valid token in, fresh 8h
    // token out, chain capped 7 days from the password START.
    if(action==="refresh_session") return res.status(200).json({...refreshSession(req),serverTimeMs:Date.now()});
    if(action==="history_session") return res.status(200).json(startHistorySession());
    // STOP signal (build 1048): distinct from a dropped connection, so
    // an autonomous server arm knows to die instead of trading on.
    if(action==="pattern_market_audits"){
      // Last-150s audits for copy-logs (Andrew 2026-12-31).
      authenticate(req);
      const since=Number.isSafeInteger(body.sinceMs)?body.sinceMs:0;
      return res.status(200).json({audits:require("../lib/kalshi-audit")
        .list(require("../lib/kalshi-disarm").sessionHash(req),since),
        serverTimeMs:Date.now()});
    }
    if(action==="pattern_disarm"){
      authenticate(req);
      require("../lib/kalshi-disarm").disarm(req);
      return res.status(200).json({ok:true,serverTimeMs:Date.now()});
    }
    // Licensed index history is NOT exposed through the passwordless public history token.
    if(action==="index_history_session") return res.status(200).json(startSession(body,"kalshi-index-history-v1"));
    if(action==="index_history_hour"){
      authenticate(req,"kalshi-index-history-v1");
      const id=body.id;
      const hour=body.hour;
      if(!["BRTI","ETHUSD_RTI","SOLUSD_RTI","XRPUSD_RTI"].includes(id)||
        !Number.isSafeInteger(hour)||hour%3600!==0||
        hour<Math.floor(Date.now()/1000)-105*86400||hour+3600>Math.floor(Date.now()/1000))
        return reject(res,400,"INVALID_INDEX_HISTORY_WINDOW");
      const params=new URLSearchParams({id,timespan:"HOUR",timestamp:new Date(hour*1000).toISOString()});
      return res.status(200).json(await kalshi("GET","/cfbenchmarks/history/values?"+params,undefined,true));
    }
    if(action==="history_get"){
      authenticate(req,"kalshi-history-v1");
      const path=historyPath(body.path);
      if(!path)return reject(res,400,"INVALID_HISTORY_PATH");
      return res.status(200).json(await kalshi("GET",path,undefined,true));
    }
    if(action==="balance"){authenticate(req);return res.status(200).json(await funds());}
    // New strategy feed, not an order permission. Existing installed clients remain compatible.
    if(action==="pattern_current_market") {
      authenticate(req);
      if(!patternSchedule.COINS.includes(body.coin))return reject(res,400,"INVALID_PATTERN_COIN");
      const discovery=require("../lib/kalshi-pattern-discovery");
      const now=Date.now();
      const target=body.nextCloseMs;
      const path=discovery.marketPath(body.coin,target,now);
      if(!path)return reject(res,400,"INVALID_PATTERN_DISCOVERY_WINDOW");
      const r=await kalshi("GET",path);
      let m=discovery.selectMarket(r,body.coin,target,Date.now());
      if(!m||!Number.isSafeInteger(m.exchange_index)||m.exchange_index<0)return res.status(200).json({market:null});
      // List rows for not-yet-open markets omit floor_strike; the
      // single-market read may carry it. Best effort only.
      if(!(Number(m.floor_strike)>0)){
        try{const one=await kalshi("GET","/markets/"+m.ticker);
          if(one.market?.ticker===m.ticker&&Number(one.market.floor_strike)>0)
            m={...m,floor_strike:one.market.floor_strike};}catch{}
      }
      const claim=marketClaim(m);
      return res.status(200).json({market:{...parseMarket(m),exchangeIndex:m.exchange_index,marketProof:patternProof(req,"market",claim)}});
    }
    if(action==="pattern_market_status"){
      authenticate(req);
      if(!patternSchedule.coinForTicker(body.ticker))return reject(res,400,"INVALID_PATTERN_MARKET");
      const r=await kalshi("GET","/markets/"+body.ticker);
      if(r.market?.ticker!==body.ticker)return reject(res,503,"PATTERN_MARKET_MISMATCH");
      return res.status(200).json({market:parseMarket(r.market)});
    }
    if(action==="pattern_exit_sample"){
      authenticate(req);
      const p=readPatternProof(req,body.position,"receipt");
      const ticker=p?.order?.ticker,closeTime=p?.closeTime,exchangeIndex=p?.exchangeIndex;
      const close=Date.parse(closeTime);
      if(!p||p.order.reduce_only||!patternSchedule.coinForTicker(ticker)||
        !Number.isSafeInteger(exchangeIndex)||exchangeIndex<0||
        !Number.isFinite(close)||
        !["YES","NO"].includes(p.rule?.side))return reject(res,409,"INVALID_PATTERN_EXIT");
      if(Date.now()>=close)return res.status(200).json({sample:null,reason:"MARKET_CLOSED"});
      const params=new URLSearchParams();params.append("tickers",ticker);
      const started=Date.now();
      const result=await kalshi("GET","/markets/orderbooks?"+params.toString());
      const observedAt=Date.now();
      if(observedAt>=close||observedAt-started>2000)return res.status(200).json({sample:null,reason:"STALE_OR_CLOSED"});
      const matches=Array.isArray(result.orderbooks)?result.orderbooks.filter(x=>x.ticker===ticker):[];
      if(matches.length!==1)return res.status(200).json({sample:null,reason:"MISSING_BOOK"});
      const gateway=require("../lib/kalshi-pattern-gateway");
      const q=gateway.exitBookSample(matches[0].orderbook_fp,p.rule.side);
      if(!q)return res.status(200).json({sample:null,reason:"NO_HELD_SIDE_BID"});
      const sample={ticker,closeTime,exchangeIndex,observedAt,...q};
      return res.status(200).json({sample:{...sample,proof:patternProof(req,"exit_quote",sample)}});
    }
    if(action==="pattern_samples"||action==="pattern_live_samples"){
      authenticate(req);
      const direct=action==="pattern_live_samples";
      // Explicit opt-in keeps installed older clients compatible during rollout.
      const partial=direct&&body.allowOneSided===true;
      if(!Array.isArray(body.markets)||body.markets.length<1||body.markets.length>9)
        return reject(res,400,"INVALID_PATTERN_MARKETS");
      const claims=body.markets.map(t=>readPatternProof(req,t,"market"));
      // An advance request avoids mobile round-trip latency at the minute boundary.
      // Still sign the actual observation time, never the intended time.
      const receivedAt=Date.now();
      const target=body.targetMs;
      const timing=require("../lib/kalshi-pattern-sample-timing");
      const plan=direct?{ok:true}:timing.planMinuteRead(target,receivedAt);
      if(!plan.ok)return res.status(200).json({samples:[],diagnostics:{reason:plan.reason,receivedAt,target}});
      const started=direct?Date.now():await timing.waitForMinute(target);
      const startReason=direct?null:timing.startReason(target,started);
      if(startReason)return res.status(200).json({samples:[],diagnostics:{reason:startReason,receivedAt,started,target}});
      if(claims.some(m=>!m||!patternSchedule.coinForTicker(m.ticker)||
        !Number.isFinite(Date.parse(m.closeTime))||started<Date.parse(m.closeTime)-(direct?120000:900000)||started>=Date.parse(m.closeTime)||
        (direct&&!require("../lib/kalshi-60-live").COINS.includes(patternSchedule.coinForTicker(m.ticker))))||
        new Set(claims.map(m=>m.ticker)).size!==claims.length)return reject(res,400,"INVALID_PATTERN_MARKETS");
      const params=new URLSearchParams();for(const m of claims)params.append("tickers",m.ticker);
      const result=await kalshi("GET","/markets/orderbooks?"+params.toString());
      const observedAt=Date.now();
      const gateway=require("../lib/kalshi-pattern-gateway");
      const diagnostics={receivedAt,started,observedAt,target:target??null,
        requestMs:observedAt-started,requested:claims.length,received:Array.isArray(result.orderbooks)?result.orderbooks.length:0};
      if(!Array.isArray(result.orderbooks))return res.status(200).json({samples:[],diagnostics:{...diagnostics,reason:"INVALID_BOOK_RESPONSE"}});
      const observationReason=direct?(observedAt-started>2000?"STALE_BOOK":null):timing.observationReason(target,started,observedAt);
      if(observationReason)return res.status(200).json({samples:[],diagnostics:{...diagnostics,reason:observationReason}});
      const samples=[];
      const missing=[],empty=[],rejections={};
      for(const m of claims){
        const matches=result.orderbooks.filter(b=>b.ticker===m.ticker);
        if(matches.length!==1||observedAt>=Date.parse(m.closeTime)){
          missing.push(m.ticker);
          rejections[m.ticker]=observedAt>=Date.parse(m.closeTime)?"MARKET_CLOSED":matches.length===0?"MISSING_BOOK":"DUPLICATE_BOOK";
          continue;
        }
        let q;
        if(partial){
          const parsed=gateway.liveBookSample(matches[0].orderbook_fp);
          q=parsed.quote;
          if(!q)rejections[m.ticker]=parsed.reason;
        }else{
          try{q=gateway.bookSample(matches[0].orderbook_fp);}catch{q=null;}
          if(!q)rejections[m.ticker]="TWO_SIDED_BOOK_UNAVAILABLE";
        }
        if(!q){empty.push(m.ticker);continue;}
        const sample={ticker:m.ticker,closeTime:m.closeTime,exchangeIndex:m.exchangeIndex,observedAt,...q};
        samples.push({...sample,proof:patternProof(req,"quote",sample)});
      }
      return res.status(200).json({samples,diagnostics:{...diagnostics,reason:"OK",accepted:samples.length,missing,empty,rejections}});
    }
    if(action==="pattern_funding_plan"||action==="pattern_funding_submit"||action==="pattern_funding_status"){
      authenticate(req);
      const funding=require("../lib/kalshi-pattern-funding");
      if(action==="pattern_funding_status")
        return res.status(200).json(await funding.fundingStatus(kalshi,body.clientId));
      if(!patternExecutionEnabled())return reject(res,409,"PATTERN_EXECUTION_DISABLED");
      if(action==="pattern_funding_plan"){
        const m=readPatternProof(req,body.market,"market");
        if(!m||!patternSchedule.coinForTicker(m.ticker)||!Number.isSafeInteger(m.exchangeIndex)||
          !Number.isFinite(Date.parse(m.closeTime))||Date.now()>=Date.parse(m.closeTime)||
          Date.now()<Date.parse(m.closeTime)-900000)return reject(res,409,"FUNDING_MARKET_STALE");
        // Sequential portfolio reads: ~1/sec bucket, no burst allowance;
        // parallel here + arm refresh 429'd at startup live 2026-12-18.
        const total=await funds();
        const balances=await kalshi("GET","/portfolio/subaccounts/balances");
        const positions=body.fast===true?await require("../lib/kalshi-pattern-gateway").accountPositions(kalshi):[];
        const managed=body.fast===true&&body.managedCycle===true&&body.manual===true;
        // Maker-30 stake cap: never fund a wager above $250.
        if(!Number.isSafeInteger(body.wagerCents)||body.wagerCents<0||
           body.wagerCents>require("../lib/kalshi-deadzone").STAKE_CAP_CENTS)
          return reject(res,409,"FUNDING_WAGER_OVER_CAP");
        const result=funding.planFunding({total,balances,destination:m.exchangeIndex,anchor:body.anchorCents,wager:body.wagerCents,manual:body.manual===true,managed});
        if(result.plan)return res.status(200).json({...result,proof:patternProof(req,"funding",result.plan)});
        if(body.fast===true&&result.state==="ready"){
          // Maker-30: funding only, no server-armed entry. Phone holds state.
          if(!require("../lib/kalshi-deadzone").enabled()||patternSchedule.coinForTicker(m.ticker)!=="BTC")
            return reject(res,409,"PATTERN_NOT_MATCHED");
          if(positions.length)return reject(res,409,"OPEN_POSITION_EXISTS");
          return res.status(200).json(result);
        }
        return res.status(200).json(result);
      }
      const plan=readPatternProof(req,body.proof,"funding");
      if(!plan)return reject(res,400,"FUNDING_INVALID_PLAN");
      const gateway=require("../lib/kalshi-pattern-gateway");
      if((await gateway.accountPositions(kalshi)).length)return reject(res,409,"FUNDING_OPEN_POSITION");
      return res.status(200).json(await funding.submitFunding({kalshi,readTotal:()=>funds(),plan}));
    }
    if(action==="pattern_open_position"){
      authenticate(req);
      // Read-only reconcile for OPEN_POSITION_EXISTS while phone flat:
      // paced portfolio read, returns live positions only.
      const gateway=require("../lib/kalshi-pattern-gateway");
      const positions=await gateway.accountPositions(kalshi);
      return res.status(200).json({positions:positions.map(x=>({ticker:x.ticker,
        quantity:String(x.position_fp),exchangeIndex:x.exchange_index??null}))});
    }
    if(action==="pattern_adopt_position"){
      authenticate(req);
      if(!patternExecutionEnabled())return reject(res,409,"PATTERN_EXECUTION_DISABLED");
      // Read-only adoption of a filled buy whose receipt frame was lost:
      // returns a signed receipt for the real open position so the phone
      // can record it (hold to settlement) instead of standing down.
      const {adoptLivePosition}=require("../lib/kalshi-fast-claim-review");
      const adopted=await adoptLivePosition(kalshi,body.ticker);
      return res.status(200).json({ticker:adopted.ticker,side:adopted.side,cycle:adopted.cycle,
        quantity:adopted.quantity,receipt:adopted.record.receipt,limitUnits:adopted.record.limitUnits,
        token:patternProof(req,"receipt",adopted.record)});
    }
    if(action==="pattern_btc_history"){
      authenticate(req);
      // Server-registry BTC history for phone seeding: relay gaps
      // must never filter a setup HISTORY_SHORT (live 2027-01-01).
      return res.status(200).json({btcHistory:require("../lib/kalshi-btc-history")
        .rows(require("../lib/kalshi-disarm").sessionHash(req))});
    }
    if(action==="pattern_review_fast_claim"){
      authenticate(req);
      // Read-only recovery of a prior lost arm. Never place a trade or infer a fill.
      const {reviewFastClaim}=require("../lib/kalshi-fast-claim-review");
      return res.status(200).json(await reviewFastClaim(kalshi,body.ticker));
    }
    if(action==="pattern_recover_settled"){
      authenticate(req);
      const gateway=require("../lib/kalshi-pattern-gateway");
      const args={ticker:body.ticker,orderId:body.orderId,side:body.side};
      if(body.managedCycle===true)return res.status(200).json(await require("../lib/kalshi-deadzone-recovery").recoverDeadZone(kalshi,args));
      return res.status(200).json(await gateway.recoverSettledEntry(kalshi,args));
    }
    if(action==="pattern_buy"||action==="pattern_sell"||action==="pattern_fills"){
      authenticate(req);
      if(!patternExecutionEnabled())return reject(res,409,"PATTERN_EXECUTION_DISABLED");
      const gateway=require("../lib/kalshi-pattern-gateway");
      if(action==="pattern_buy"){
        const dz=require("../lib/kalshi-deadzone");
        if(!dz.enabled())return reject(res,409,"PATTERN_NOT_MATCHED_DISABLED");
        // Version gate: old clients (slow-bulk v15 and earlier)
        // send rule 95 with a different/no strategyVersion and stand
        // down; they never get leave-10 orders under old state-
        // machine assumptions. linesChecksum is ignored: leave-10
        // has no lines, VERSION is the gate.
        if(body.strategyVersion!==dz.VERSION||body.ruleId!==dz.RULE_ID)
          return reject(res,409,"PATTERN_NOT_MATCHED_RULE");
        const hitPrior=readPatternProof(req,body.hitPrior,"quote"),hit=readPatternProof(req,body.hit,"quote"),
          prior=readPatternProof(req,body.prior,"quote"),entry=readPatternProof(req,body.entry,"quote");
        if(!hitPrior||!hit||!prior||!entry)return reject(res,409,"PATTERN_NOT_MATCHED_PROOF");
        const started=Date.now();
        const readFastFunds=market=>require("../lib/kalshi-pattern-funding").readMarketFunds({readTotal:()=>funds(),kalshi,exchangeIndex:market.exchange_index});
        const cls=dz.parseClassification(body.classification);
        const {BtcSeries}=require("../lib/kalshi-btc");
        const btc=new BtcSeries();btc.seed(body.btcHistory);
        const marketClaimBody=readPatternProof(req,body.market,"market");
        const record=await gateway.enter({kalshi,marketFunds:readFastFunds,hitPrior,hit,prior,entry,id:body.ruleId,mirrored:body.mirrored,markUnits:body.markUnits,cycle:body.cycle,percent:body.percent,mode:body.mode,
          btc,targetUsd:marketClaimBody?.ticker===entry.ticker?marketClaimBody.targetUsd:null,
          dailyNetCents:Number.isSafeInteger(body.dailyNetCents)?body.dailyNetCents:0,
          firstDay:body.firstDay===true,
          crossed30Before:body.crossed30Before===true||cls.crossed30Before===true,
          eligible:body.eligible??cls.eligible,
          anchorCents:body.anchorCents,wagerCents:body.wagerCents,requireFunded:body.requireFunded===true});
        console.info("PATTERN_ENTRY_TIMING",JSON.stringify({ticker:entry.ticker,serverMs:Date.now()-started,timing:record.timing}));
        // Receipt carries filled + remaining: a resting order may be
        // unfilled (filled 0.00, remaining >0) until it fills,
        // expires at close, or is canceled on STOP.
        return res.status(200).json({receipt:record.receipt,rule:record.rule,budgetCents:record.budgetCents,equityCents:record.equityCents,cashCents:record.cashCents,exchangeCashCents:record.exchangeCashCents,limitUnits:record.limitUnits,resting:false,hitAtMs:record.hitAtMs,windowAtMs:record.windowAtMs,lastLe30AtMs:record.lastLe30AtMs,cross40AtMs:record.cross40AtMs,dt30Ms:record.dt30Ms,eligible:record.eligible,classification:record.classification,strategyVersion:record.strategyVersion,token:patternProof(req,"receipt",record)});
      }
      const position=readPatternProof(req,body.position,"receipt");
      if(!position)return reject(res,400,"INVALID_PATTERN_RECEIPT");
      if(action==="pattern_fills")return res.status(200).json(await gateway.fills(kalshi,position));
      // Phone fallback sell-7 EMA gate, verified server-side.
      const dz=require("../lib/kalshi-deadzone");
      if(body.strategyVersion!==dz.VERSION)
        return reject(res,409,"PATTERN_SELL_VERSION");
      const quote=readPatternProof(req,body.quote,"quote")||
        readPatternProof(req,body.quote,"exit_quote");
      if(!quote)return reject(res,409,"INVALID_PATTERN_EXIT_QUOTE");
      const {BtcSeries}=require("../lib/kalshi-btc");
      const btc=new BtcSeries();btc.seed(body.btcHistory);
      const marketClaimBody=readPatternProof(req,body.market,"market");
      const record=await gateway.exit({kalshi,position,quote,
        attempt:body.attempt,btc,
        targetUsd:marketClaimBody?.ticker===quote.ticker?marketClaimBody.targetUsd:null});
      return res.status(200).json({receipt:record.receipt,rule:record.rule,
        reason:record.reason,attempt:record.attempt,cycle:record.cycle,
        lineUnits:record.lineUnits,sellLineUnits:record.sellLineUnits,
        bidUnits:record.bidUnits,askUnits:record.askUnits,
        floorUnits:record.floorUnits,limitUnits:record.limitUnits,
        strategyVersion:record.strategyVersion,
        token:patternProof(req,"receipt",record)});
    }
    if(action==="pattern_brti_stream"){
      // Recorder-only feed disabled by default: a second always-open
      // function doubled hosting usage and exhausted the free quota.
      // Old phone builds reconnecting get a fast refusal, not a stream.
      if(process.env.BRTI_STREAM_ENABLED!=="true")return reject(res,403,"BRTI_STREAM_DISABLED");
      authenticate(req);
      const {streamBrti}=require("../lib/kalshi-brti-stream");
      return await streamBrti(req,res,wsAuthHeaders(),()=>authenticate(req));
    }
    if(action==="pattern_live_stream"||action==="pattern_fast_preview"){
      authenticate(req);
      const coins=["BTC"]; // dead-zone BTC only
      if(!Array.isArray(body.markets)||body.markets.length<1||body.markets.length>coins.length)
        return reject(res,400,"INVALID_PATTERN_MARKETS");
      const claims=body.markets.map(t=>readPatternProof(req,t,"market"));
      const now=Date.now();
      const adaptive=action==="pattern_live_stream"&&body.adaptive===true;
      if(adaptive&&(!require("../lib/kalshi-deadzone").enabled()||claims.some(m=>!m||patternSchedule.coinForTicker(m.ticker)!=="BTC")))return reject(res,409,"PATTERN_NOT_MATCHED");
      if(claims.some(m=>!m||!coins.includes(patternSchedule.coinForTicker(m.ticker))||
        !Number.isSafeInteger(m.exchangeIndex)||m.exchangeIndex<0||
        !Number.isFinite(Date.parse(m.closeTime))||now<Date.parse(m.closeTime)-(adaptive?900000:145000)||now>=Date.parse(m.closeTime))||
        new Set(claims.map(m=>m.ticker)).size!==claims.length||
        new Set(claims.map(m=>m.closeTime)).size!==1||
        new Set(claims.map(m=>patternSchedule.coinForTicker(m.ticker))).size!==claims.length)
        return reject(res,400,"INVALID_PATTERN_MARKETS");
      const {streamPatternQuotes}=require("../lib/kalshi-pattern-live-stream");
      let preview=null;
      if(action==="pattern_fast_preview"){
        const {FastEntryPreview,readFastRisk,validPolicy}=require("../lib/kalshi-fast-entry-preview");
        if(!validPolicy(body.anchorCents,body.wagerCents))return reject(res,400,"INVALID_FAST_PREVIEW_POLICY");
        // Only GET requests are available to preview risk preparation. No
        // order, transfer or other upstream write can be reached by this mode.
        const readOnly=(method,path)=>{if(method!=="GET")throw Error("FAST_PREVIEW_READ_ONLY");return kalshi(method,path);};
        preview=new FastEntryPreview({claims,anchorCents:body.anchorCents,wagerCents:body.wagerCents,
          readRisk:()=>readFastRisk({kalshi:readOnly,readTotal:()=>funds()})});
      }
      let fast=null;
      if(body.fastArm!=null){
        // Server-side leave-10 buy trigger inside this stream.
        // Version gate: old clients (no/wrong strategyVersion) are
        // refused definite and stand down; capabilities VERSION
        // mismatch already stops them at START.
        const dz=require("../lib/kalshi-deadzone");
        if(!adaptive||claims.length!==1||!patternExecutionEnabled()||
           !dz.enabled()||body.fastArm.strategyVersion!==dz.VERSION)
          return reject(res,409,"FAST_ARM_INVALID");
        const a=body.fastArm;
        // Flat lock seed; phoneSeed object accepted as alias.
        // linesChecksum ignored (no lines in leave-10).
        const ps=a.phoneSeed!=null&&typeof a.phoneSeed==="object"?a.phoneSeed:{};
        const cls=dz.parseClassification(a.classification);
        let seed=null;
        const side=a.side??ps.side??cls.side;
        if(side!=null){
          seed={side,phoneSeed:a.phoneSeed!=null,
            hitAtMs:a.hitAtMs??ps.hitAtMs??cls.hitAtMs,
            crossed30Before:a.crossed30Before===true||ps.crossed30Before===true||cls.crossed30Before===true,
            eligible:a.eligible??ps.eligible??cls.eligible};
          if(a.hitPrior!=null||a.hit!=null){
            const hitPrior=readPatternProof(req,a.hitPrior,"quote"),
                  hit=readPatternProof(req,a.hit,"quote");
            if(!hitPrior||!hit)return reject(res,409,"FAST_ARM_SEED");
            seed.hitPrior=hitPrior;seed.hit=hit;seed.hitAtMs=hit.observedAt;
          }
        }
        try{
          const {DeadZoneFastArm}=require("../lib/kalshi-deadzone-fast");
          // No auto-sell/auto-repeat in leave-10, whatever the
          // phone sends; mode must be initial (arm enforces).
          const {BtcSeries}=require("../lib/kalshi-btc");
          const armBtc=new BtcSeries();
          // Server BTC history carries through rotations/reconnects
          // (registry) merged with the phone seed: a short phone
          // seed must never reset 5-min filter history.
          armBtc.merge(require("../lib/kalshi-btc-history").rows(require("../lib/kalshi-disarm").sessionHash(req)));
          armBtc.merge(a.btcHistory);
          fast=new DeadZoneFastArm({claim:claims[0],anchorCents:a.anchorCents,
            wagerCents:a.wagerCents,percent:a.percent,cycle:a.cycle,seed,
            btc:armBtc,sizingMode:a.sizingMode||"full",
            dailyNetCents:Number.isSafeInteger(a.dailyNetCents)?a.dailyNetCents:0,
            firstDay:a.firstDay===true,
            equityAnchorCents:Number.isSafeInteger(a.equityAnchorCents)?a.equityAnchorCents:null,
            dayKey:typeof a.dayKey==="string"?a.dayKey:null,
            mode:a.mode||"initial",strategyVersion:a.strategyVersion,kalshi,
            readFunds:market=>require("../lib/kalshi-pattern-funding")
              .readMarketFunds({readTotal:()=>funds(),kalshi,exchangeIndex:market.exchange_index})});
        }catch(e){
          return reject(res,409,"FAST_ARM_INVALID");
        }
        fast.start();
      }
      // Sell-7 EMA arm (phone-armed on rotation, or chained).
      let sellArm=null;
      if(body.sellArm!=null){
        const dz=require("../lib/kalshi-deadzone");
        const a=body.sellArm;
        if(!adaptive||claims.length!==1||!patternExecutionEnabled()||
           !dz.enabled()||a.strategyVersion!==dz.VERSION)
          return reject(res,409,"SELL_ARM_INVALID");
        const position=readPatternProof(req,a.position,"receipt");
        if(!position||position.order?.ticker!==claims[0].ticker)
          return reject(res,409,"SELL_ARM_INVALID");
        try{
          const {DeadZoneSellArm}=require("../lib/kalshi-deadzone-sell-fast");
          const {BtcSeries}=require("../lib/kalshi-btc");
          const armBtc=new BtcSeries();
          armBtc.merge(require("../lib/kalshi-btc-history").rows(require("../lib/kalshi-disarm").sessionHash(req)));
          armBtc.merge(a.btcHistory);
          const cls=dz.parseClassification(a.classification);
          sellArm=new DeadZoneSellArm({claim:claims[0],side:a.side,
            qty:a.qty,cycle:a.cycle,attempt:a.attempt,
            strategyVersion:a.strategyVersion,btc:armBtc,kalshi,
            anchorCents:a.anchorCents,wagerCents:a.wagerCents,
            percent:a.percent,sizingMode:a.sizingMode||"full",
            dailyNetCents:Number.isSafeInteger(a.dailyNetCents)?a.dailyNetCents:0,
            firstDay:a.firstDay===true,
            equityAnchorCents:Number.isSafeInteger(a.equityAnchorCents)?a.equityAnchorCents:null,
            dayKey:typeof a.dayKey==="string"?a.dayKey:null,
            hitAtMs:cls.hitAtMs??null,eligible:true});
        }catch(e){return reject(res,409,"SELL_ARM_INVALID");}
      }
      const disarmLib=require("../lib/kalshi-disarm");
      // Audit-only continuation (classified/filtered market, phone
      // stream off): records last-150s rows to close, can never
      // order. It must not stamp the session (that would supersede
      // the phone's trading stream) and is not superseded by it.
      const auditOnlyStream=body.auditOnly===true&&!fast&&!sellArm;
      const streamOpenedAt=auditOnlyStream?0:disarmLib.noteStreamOpen(req);
      const verifySession=()=>{
        authenticate(req);
        if(disarmLib.isDisarmed(req))throw Object.assign(new Error("SESSION_DISARMED"),{status:403});
        // A newer stream for this session (rotation/reconnect) owns
        // trading; this disconnected zombie must not order.
        if(!auditOnlyStream&&disarmLib.superseded(req,streamOpenedAt))
          throw Object.assign(new Error("SESSION_SUPERSEDED"),{status:403});
      };
      // Server autonomy (build 1048): only streams the phone opened as
      // autonomous (takeover/holding) or a chain invocation continue
      // past a phone disconnect. Chain = fresh invocation of this same
      // endpoint with serialized arm state, forwarded session auth.
      const autonomousEnabled=body.autonomous===true;
      const chainAutonomous=async state=>{
        if(disarmLib.isDisarmed(req))return false;
        // Phone reconnected / rotated: newer stream owns trading.
        // Audit-only recording chains anyway: it cannot order, and
        // the phone moving to the next market is exactly when the
        // filtered market's audit still needs finishing.
        if(!state.auditOnly&&disarmLib.superseded(req,streamOpenedAt))return false;
        const host=String(req.headers?.host||"");
        if(!/^[A-Za-z0-9.-]+(:[0-9]+)?$/.test(host))return false;
        let markets=body.markets,fastArm=state.fastArm,sellArmBody=state.sellArm;
        if(state.reason==="MARKET_CLOSED"){
          // Server-only rollover (Andrew 2026-12-31): a position in
          // the CLOSED market settles on Kalshi; it cannot be sold
          // and does not block arming the next market. Anchor and
          // daily net move by the real equity delta server-side, so
          // sizing compounds and the $2,000 cap stays honest with
          // the phone dark. Unknown-outcome orders keep stable
          // client ids, so overlap can never double-buy a market.
          const discovery=require("../lib/kalshi-pattern-discovery");
          // Current open market at/after the old close is the next one.
          const r=await kalshi("GET",discovery.marketPath("BTC",undefined,Date.now()));
          const m=discovery.selectMarket(r,"BTC",undefined,Date.now());
          if(m&&Date.parse(m.close_time)<=Date.parse(state.closeTime))return false;
          if(!m||!Number.isSafeInteger(m.exchange_index)||m.exchange_index<0)return false;
          const claim=marketClaim(m);
          markets=[patternProof(req,"market",claim)];
          let equityCents=null;
          try{equityCents=(await funds()).equityCents;}catch{}
          fastArm=require("../lib/kalshi-autonomous").rolloverFastArm(
            {...state,equityCents,nowMs:Date.now()});
          sellArmBody=null;
          if(!fastArm)return false;
        }
        const auditOnlyChain=state.auditOnly===true&&!fastArm&&!sellArmBody&&
          state.auditState?.ticker===state.ticker;
        if(!fastArm&&!sellArmBody&&!auditOnlyChain)return false;
        const payload={action:"pattern_live_stream",adaptive:true,autonomous:true,
          markets,...(fastArm?{fastArm}:{}),...(sellArmBody?{sellArm:sellArmBody}:{}),
          ...(auditOnlyChain?{auditOnly:true}:{}),
          ...(Array.isArray(state.btcHistory)?{btcHistory:state.btcHistory}:{}),
          ...(state.auditState?{auditState:state.auditState}:{})};
        const ctrl=new AbortController();
        const timeout=setTimeout(()=>ctrl.abort(),15000);
        try{
          // Server refreshes its own session in the chain (7-day
          // chain cap from the password START still applies), so
          // trading survives days with the phone dark. STOP disarm
          // is keyed by session chain, not token, so it still dies.
          let auth=String(req.headers?.authorization??req.headers?.Authorization??"");
          try{
            const sess=authenticate(req);
            if(sess.expiresAt-Date.now()<2*60*60*1000)
              auth="Bearer "+refreshSession(req).sessionToken;
          }catch{return false;}
          const resp=await fetch(`https://${host}/api/kalshi`,{method:"POST",
            headers:{"Content-Type":"application/json",
              Authorization:auth},
            body:JSON.stringify(payload),signal:ctrl.signal});
          const ok=resp.ok;
          // Headers received = new invocation armed. Abort our side;
          // that disconnect is exactly what autonomy continues past.
          ctrl.abort();
          return ok;
        }catch{return false;}
        finally{clearTimeout(timeout);}
      };
      return await streamPatternQuotes(req,res,claims,wsAuthHeaders(),verifySession,
        sample=>patternProof(req,"quote",sample),preview,adaptive,fast,
        record=>({receipt:record.receipt,rule:record.rule,budgetCents:record.budgetCents,equityCents:record.equityCents,
          cashCents:record.cashCents,exchangeCashCents:record.exchangeCashCents,limitUnits:record.limitUnits,resting:false,hitAtMs:record.hitAtMs,windowAtMs:record.windowAtMs,lastLe30AtMs:record.lastLe30AtMs,cross40AtMs:record.cross40AtMs,dt30Ms:record.dt30Ms,eligible:record.eligible,classification:record.classification,strategyVersion:record.strategyVersion,
          timing:record.timing,fillLog:record.fillLog,fillUnits:record.fillUnits,token:patternProof(req,"receipt",record)}),
        sellArm,
        record=>({receipt:record.receipt,rule:record.rule,reason:record.reason,
          attempt:record.attempt,cycle:record.cycle,peakUnits:record.peakUnits,lineUnits:record.lineUnits,sellLineUnits:record.sellLineUnits,hitAtMs:record.hitAtMs,lastLe30AtMs:record.lastLe30AtMs,cross40AtMs:record.cross40AtMs,dt30Ms:record.dt30Ms,eligible:record.eligible,classification:record.classification,strategyVersion:record.strategyVersion,
          bidUnits:record.bidUnits,askUnits:record.askUnits,floorUnits:record.floorUnits,limitUnits:record.limitUnits,fillUnits:record.fillUnits,fillLog:record.fillLog,timing:record.timing,sellGate:record.sellGate??null,
          token:patternProof(req,"receipt",record)}),
        (record,arm,btc)=>require("../lib/kalshi-deadzone-sell-fast").autoSellArm(record,arm,btc),
        null, // makeAutoBuybackArm: no repeats
        autonomousEnabled?{enabled:true,chain:chainAutonomous,
auditState:(body.auditState&&typeof body.auditState==="object"&&
            body.auditState.ticker===claims[0].ticker)?body.auditState:
            // Phone re-arm carries no audit seed: recover this
            // market's recorded audit (filter decision included)
            // so the final header is not filter=null.
            (require("../lib/kalshi-audit").list(disarmLib.sessionHash(req))
              .find(a=>a.ticker===claims[0].ticker)??null),
          btcRecord:rows=>require("../lib/kalshi-btc-history")
            .record(disarmLib.sessionHash(req),rows),
          // Audit-only continuation seeds BTC from chain + registry.
          btcSeed:[...require("../lib/kalshi-btc-history")
              .rows(disarmLib.sessionHash(req)),
            ...(Array.isArray(body.btcHistory)?body.btcHistory:[])],
          positionToken:null,
          audit:a=>require("../lib/kalshi-audit")
            .record(disarmLib.sessionHash(req),a)}:null);
    }
    if(action==="pattern_stream") {
      authenticate(req);
      if(!patternSchedule.coinForTicker(body.ticker))return reject(res,400,"INVALID_PATTERN_MARKET");
      const {streamQuotes}=require("../lib/kalshi-quote-stream");
      return await streamQuotes(req,res,body.ticker,wsAuthHeaders(),()=>authenticate(req));
    }
    if(action==="current_market") {
      const r=await kalshi("GET","/markets?series_ticker=KXBTC15M&status=open&limit=100");
      const now=Date.now();
      const matches=(r.markets||[]).filter(m=>validateTicker(m.ticker) &&
        ["active","open"].includes(m.status) && Number.isFinite(Date.parse(m.close_time)) &&
        Date.parse(m.close_time)-900000<=now && Date.parse(m.close_time)>now);
      return res.status(200).json({market:matches.length===1?parseMarket(matches[0]):null});
    }
    if(action==="fills"){
      authenticate(req);
      if(typeof body.orderId!=="string"||!/^[-A-Za-z0-9]{8,128}$/.test(body.orderId))
        return reject(res,400,"INVALID_ORDER_ID");
      const all=[];let cursor="";
      for(let i=0;i<20;i++){
        const p="/portfolio/fills?order_id="+encodeURIComponent(body.orderId)+
          "&limit=1000"+(cursor?"&cursor="+encodeURIComponent(cursor):"");
        const r=await kalshi("GET",p);
        all.push(...(r.fills||[]).map(f=>({
          fill_id:f.fill_id,count_fp:f.count_fp,outcome_side:f.outcome_side,
          action:f.action,created_time:f.created_time??null,yes_price_dollars:f.yes_price_dollars,
          no_price_dollars:f.no_price_dollars,fee_cost:f.fee_cost
        })));
        cursor=r.cursor||"";
        if(!cursor)return res.status(200).json({fills:all});
      }
      return reject(res,503,"INCOMPLETE_FILLED_ORDERS");
    }
    if(!validateTicker(body.ticker))return reject(res,400,"INVALID_MARKET");
    if(action==="stream") {
      authenticate(req);
      const {streamQuotes}=require("../lib/kalshi-quote-stream");
      return await streamQuotes(req,res,body.ticker,wsAuthHeaders(),()=>authenticate(req));
    }
    if(action==="market"){
      const r=await kalshi("GET","/markets/"+body.ticker);
      return res.status(200).json({market:parseMarket(r.market)});
    }
    if(action==="asks") {
      const r=await kalshi("GET","/markets/"+body.ticker+"/orderbook");
      return res.status(200).json({yes:quote(r,"YES"),no:quote(r,"NO")});
    }
    if(action==="ask") {
      if(!["YES","NO"].includes(body.outcome))return reject(res,400,"INVALID_OUTCOME");
      const r=await kalshi("GET","/markets/"+body.ticker+"/orderbook");
      return res.status(200).json({ask:quote(r,body.outcome)});
    }
    if(action==="prepare_order"){
      authenticate(req);
      return reject(res,409,"LEGACY_TRADING_DISABLED"); // fail closed if pattern env lost
      const current=await kalshi("GET","/markets/"+body.ticker);
      const market=current.market;
      const close=Date.parse(market?.close_time);
      if(!["active","open"].includes(market?.status)||!Number.isFinite(close)||close<=Date.now()||close>Date.now()+900000)
        return reject(res,409,"OUTSIDE_TRADE_WINDOW");
      const f=await marketFunds(market);
      if(f.equityCents<10000)return reject(res,409,"BELOW_100_MINIMUM");
      const expiresAt=Math.min(close,Date.now()+PREPARED_TTL_MS);
      if(f.maxCount===0)console.info("KALSHI_EXCHANGE_FUNDS_UNAVAILABLE",JSON.stringify({exchangeIndex:f.exchangeIndex,hasExchangeCash:f.exchangeCashCents>0}));
      return res.status(200).json({...f,expiresAt,permit:issuePermit(req,{ticker:body.ticker,closeTime:market.close_time,maxCount:f.maxCount,exchangeIndex:f.exchangeIndex,expiresAt})});
    }
    if(action==="order"){
      authenticate(req);
      return reject(res,409,"LEGACY_TRADING_DISABLED"); // fail closed if pattern env lost
      const receivedAt=Date.now();
      if(!["YES","NO"].includes(body.outcome)||!Number.isInteger(body.count)||
        body.count<1||body.count>1000)return reject(res,400,"INVALID_ORDER");
      let exchangeIndex;
      if(body.permit!==undefined){
        const p=readPermit(req,body.permit,body.ticker,body.count);
        if(!p)return reject(res,409,"PREPARED_ORDER_INVALID");
        if(!validEntryWindow(p.closeTime))return reject(res,409,"OUTSIDE_TRADE_WINDOW");
        exchangeIndex=p.exchangeIndex;
      }else{
        // Existing APKs retain the original just-in-time checks.
        const current=await kalshi("GET","/markets/"+body.ticker);
        const market=current.market;
        if(!["active","open"].includes(market?.status)||!validEntryWindow(market.close_time))
          return reject(res,409,"OUTSIDE_TRADE_WINDOW");
        const f=await marketFunds(market);
        if(f.equityCents<10000)return reject(res,409,"BELOW_100_MINIMUM");
        if(body.count>f.maxCount)
          return reject(res,409,"BUDGET_EXCEEDED");
        exchangeIndex=f.exchangeIndex;
        if(!validEntryWindow(market.close_time))return reject(res,409,"OUTSIDE_TRADE_WINDOW");
      }
      // NO second price check. Submit an immediate-or-cancel limit order.
      // The V2 YES-scale ask of 31c buys NO for at most 69c.
      const order={
        ticker:body.ticker,
        client_order_id:clientOrderId(body.ticker),
        side:body.outcome==="YES"?"bid":"ask",
        count:body.count.toFixed(2),
        price:body.outcome==="YES"?"0.6900":"0.3100",
        time_in_force:"immediate_or_cancel",
        self_trade_prevention_type:"taker_at_cross",
        cancel_order_on_pause:true,
        exchange_index:exchangeIndex
      };
      const sendAt=Date.now();
      const r=await kalshi("POST","/portfolio/events/orders",order);
      const responseAt=Date.now();
      const o=r.order||r;
      return res.status(200).json({
        clientId:o.client_order_id??order.client_order_id,
        orderId:o.order_id||null,
        fillCount:o.fill_count??null,
        remainingCount:o.remaining_count??null,
        timing:{receivedAt,sendAt,responseAt,bridgePrepMs:sendAt-receivedAt,exchangeRoundTripMs:responseAt-sendAt}
      });
    }
    return reject(res,400,"UNSUPPORTED_ACTION");
  }catch(e){
    const status=Number(e.status)||500;
    if(status===429 && Number.isSafeInteger(e.retryAfter))res.setHeader("Retry-After",String(e.retryAfter));
    return reject(res,status,status===500?"SERVER_ERROR":e.message);
  }
};

module.exports._test={permitMac,patternProof,readPatternProof};
