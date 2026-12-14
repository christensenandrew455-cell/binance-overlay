"use strict";
// Read-only authenticated BRTI relay. Never sends orders, and never logs raw frames.
function parseBrti(event){
 const m=event?.msg;
 if(event?.type!=="cfbenchmarks_value_5hz"||m?.index_id!=="BRTI")return null;
 const value=typeof m.value_usd==="string"&&/^\d+(?:\.\d{1,8})?$/.test(m.value_usd)?m.value_usd:null;
 if(!value||!(Number(value)>0)||!Number.isSafeInteger(m.source_ts_ms)||m.source_ts_ms<=0)return null;
 return {sourceMs:m.source_ts_ms,price:value};
}
async function streamBrti(req,res,headers,verifySession){
 const WebSocket=require("ws");
 res.status(200);res.setHeader("Content-Type","application/x-ndjson; charset=utf-8");
 res.setHeader("Cache-Control","no-store, no-transform");res.setHeader("X-Accel-Buffering","no");res.flushHeaders?.();
 await new Promise(resolve=>{
  let ws,timer,heartbeat,done=false,lastTick=Date.now(),lastSource=0;
  function finish(reason){
   if(done)return;done=true;clearTimeout(timer);clearInterval(heartbeat);ws?.terminate();
   if(!res.writableEnded&&!res.destroyed){if(!res.writableNeedDrain)res.write(JSON.stringify({type:"end",reason,at:Date.now()})+"\n");res.end();}
   resolve();
  }
  function emit(frame){if(!done&&!res.write(JSON.stringify(frame)+"\n"))finish("BACKPRESSURE");}
  res.on("close",()=>finish("CLIENT_CLOSED"));
  timer=setTimeout(()=>finish("STREAM_ROTATE"),240000);
  heartbeat=setInterval(()=>{
   try{verifySession();}catch{finish("SESSION_EXPIRED");return;}
   if(Date.now()-lastTick>20000){finish("BRTI_NO_DATA");return;}
   emit({type:"heartbeat",at:Date.now()});
  },3000);
  try{
   ws=new WebSocket("wss://external-api-ws.kalshi.com/trade-api/ws/v2",{headers,handshakeTimeout:7000,maxPayload:1024*1024,perMessageDeflate:false});
   ws.on("open",()=>ws.send(JSON.stringify({id:1,cmd:"subscribe",params:{channels:["cfbenchmarks_value_5hz"],index_ids:["BRTI"]}})));
   ws.on("close",()=>finish("UPSTREAM_CLOSED"));ws.on("error",()=>finish("UPSTREAM_ERROR"));
   ws.on("message",raw=>{
    if(done)return;
    try{
     const event=JSON.parse(raw.toString());
     if(["error","unsubscribed"].includes(event.type)){finish("BRTI_SUBSCRIPTION_ERROR");return;}
     const tick=parseBrti(event);if(!tick)return;
     const now=Date.now();
     if(tick.sourceMs<=lastSource||now-tick.sourceMs>10000||tick.sourceMs-now>2000)return;
     lastSource=tick.sourceMs;lastTick=now;
     emit({type:"brti",at:now,...tick});
    }catch{finish("BRTI_PARSE_ERROR");}
   });
  }catch{finish("BRTI_CONNECT_FAILED");}
 });
}
module.exports={parseBrti,streamBrti};
