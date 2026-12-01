"use strict";
// Fixed public market-data endpoint. The API key stays server-side.
module.exports=async function(req,res){
  res.setHeader("Cache-Control","no-store");
  res.setHeader("X-Content-Type-Options","nosniff");
  const fail=(status,error)=>res.status(status).json({error});
  if(req.method!=="GET")return fail(405,"METHOD_NOT_ALLOWED");
  const {start,end,symbol="BTCUSD"}=req.query||{};
  const allowed=new Set(["BTCUSD","ETHUSD","SOLUSD","XRPUSD","DOGEUSD","BNBUSD","HYPEUSD","NEARUSD","ZECUSD"]);
  if(typeof symbol!=="string"||!allowed.has(symbol))return fail(400,"INVALID_SYMBOL");
  if(typeof start!=="string"||typeof end!=="string"||!/^\d{13}$/.test(start)||!/^\d{13}$/.test(end))return fail(400,"INVALID_RANGE");
  const a=Number(start),b=Number(end),count=(b-a)/60000;
  if(a%60000||b%60000||count<1||count>1000||b>Date.now())return fail(400,"INVALID_RANGE");
  const key=process.env.BINANCE_API_KEY;
  if(!key||!key.trim())return fail(503,"BINANCE_API_KEY_NOT_CONFIGURED");
  try{
    const url=new URL("https://api.binance.us/api/v3/klines");
    url.search=new URLSearchParams({symbol,interval:"1m",startTime:String(a),endTime:String(b-1),limit:String(count)}).toString();
    const upstream=await fetch(url,{headers:{"X-MBX-APIKEY":key},signal:AbortSignal.timeout(15000),redirect:"error"});
    if(!upstream.ok){
      if(upstream.status===429||upstream.status===418){
        const retry=upstream.headers.get("Retry-After");
        if(retry&&/^\d+$/.test(retry))res.setHeader("Retry-After",retry);
        return fail(429,"BINANCE_RATE_LIMITED");
      }
      return fail(502,"BINANCE_HTTP_"+upstream.status);
    }
    const rows=await upstream.json();
    if(!Array.isArray(rows)||rows.length>count)return fail(502,"BINANCE_INVALID_RESPONSE");
    return res.status(200).json({source:"Binance.US",symbol,interval:"1m",candles:rows});
  }catch{return fail(502,"BINANCE_NETWORK_OR_RESPONSE_ERROR");}
};
