"use strict";
// Standalone research runner, using only market-data GETs and WebSocket subscriptions.
// Never places orders, never uses account balance. Requires locally supplied API credentials.
// Run: KALSHI_API_KEY_ID=... KALSHI_KEY_FILE=/private/key.pem node tools/kalshi-micro-paper-run.js
const fs=require("node:fs"),crypto=require("node:crypto"),WebSocket=require("ws");
const {Orderbook}=require("../lib/kalshi-quote-stream");
const {COINS}=require("../lib/kalshi-pattern-schedule");
const {PaperExperiment}=require("../lib/kalshi-micro-paper");
const id=process.env.KALSHI_API_KEY_ID,file=process.env.KALSHI_KEY_FILE;
if(!id||!file)throw Error("Set KALSHI_API_KEY_ID and KALSHI_KEY_FILE locally; never commit credentials");
const key=crypto.createPrivateKey(fs.readFileSync(file));
const hours=Number(process.env.MICRO_HOURS||8);
if(!Number.isFinite(hours)||hours<=0||hours>12)throw Error("MICRO_HOURS must be between 0 and 12");
const output=process.env.MICRO_OUTPUT||"micro-paper-"+Date.now();
const fd=fs.openSync(output+".ndjson","wx",0o600);
const log=x=>fs.writeSync(fd,JSON.stringify(x)+"\n");
const experiment=new PaperExperiment({emit:log});
const sockets=new Set();let stopping=false;
const end=Date.now()+hours*3600000;
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
function headers(path){
 const ts=String(Date.now());
 const sig=crypto.sign("sha256",Buffer.from(ts+"GET"+path),{key,padding:crypto.constants.RSA_PKCS1_PSS_PADDING,saltLength:32}).toString("base64");
 return {"KALSHI-ACCESS-KEY":id,"KALSHI-ACCESS-TIMESTAMP":ts,"KALSHI-ACCESS-SIGNATURE":sig};
}
async function market(coin){
 const path="/trade-api/v2/markets",u=new URL("https://external-api.kalshi.com"+path);
 u.searchParams.set("series_ticker","KX"+coin+"15M");u.searchParams.set("status","open");u.searchParams.set("limit","100");
 const r=await fetch(u,{headers:headers(path),signal:AbortSignal.timeout(8000)});
 if(!r.ok)throw Error("MARKET_HTTP_"+r.status);
 const j=await r.json(),now=Date.now();
 const rows=(j.markets||[]).filter(m=>m.ticker?.startsWith("KX"+coin+"15M-")&&Date.parse(m.close_time)>now&&Date.parse(m.close_time)-900000<=now);
 if(rows.length!==1)return null;
 return {ticker:rows[0].ticker,closeAt:Date.parse(rows[0].close_time)};
}
function levels(book,side){
 const own=book.books[side],other=book.books[side==="yes"?"no":"yes"];
 const best=m=>{let b=null;for(const [p,q] of m)if(q>0n&&(b===null||p>b))b=p;return b;};
 const bid=best(own),opp=best(other);
 return {bid,bidSize:bid===null?0:Number(own.get(bid))/100,ask:opp===null?null:10000-opp,askSize:opp===null?0:Number(other.get(opp))/100};
}
async function record(m){
 if(stopping||Date.now()>=m.closeAt)return;
 const book=new Orderbook(m.ticker);let latest=null,reason="window_ended";
 await new Promise(resolve=>{
  let done=false,ws,timeout,heartbeat;
  const finish=why=>{if(done)return;done=true;reason=why;clearTimeout(timeout);clearInterval(heartbeat);
   if(ws){sockets.delete(ws);ws.terminate();}resolve();};
  try{
   ws=new WebSocket("wss://external-api-ws.kalshi.com/trade-api/ws/v2",{headers:headers("/trade-api/ws/v2"),handshakeTimeout:7000,maxPayload:2*1024*1024});
   sockets.add(ws);
   timeout=setTimeout(()=>finish("market_close"),Math.max(0,m.closeAt-Date.now()));
   heartbeat=setInterval(()=>{if(stopping||Date.now()>=end)finish("stopped");else if(latest)log({type:"sample_500ms",sampleAt:Date.now(),quote:latest,ageMs:Date.now()-latest.receivedAt});},500);
   ws.on("open",()=>ws.send(JSON.stringify({id:1,cmd:"subscribe",params:{channels:["orderbook_delta"],market_ticker:m.ticker,update_interval_ms:0}})));
   ws.on("message",data=>{
    if(done)return;
    const receivedAt=Date.now();
    try{
     const e=JSON.parse(data.toString());if(e.type==="error")throw Error("exchange_error");
     if(!book.apply(e))return;
     const exchangeAt=e.sending_ts_ms??e.msg.ts_ms;
     const q={...m,receivedAt,exchangeAt,seq:e.seq,yes:levels(book,"yes"),no:levels(book,"no")};
     if(q.yes.bid!==null&&q.no.bid!==null&&q.yes.bid+q.no.bid>=10000)throw Error("crossed_book");
     latest=q;log({type:"book",...q});experiment.observe(q);
    }catch(e){finish("invalid_or_gapped_feed");}
   });
   ws.on("error",()=>finish("socket_error"));ws.on("close",()=>finish("socket_closed"));
  }catch{finish("connect_failed");}
 });
 experiment.expire(m.ticker,Date.now(),reason);
 log({type:"stream_end",...m,reason});
}
function report(){
 const p=experiment.report();p.generatedAt=new Date().toISOString();
 const tmp=output+".json.tmp";
 fs.writeFileSync(tmp,JSON.stringify(p,null,2),{mode:0o600});fs.renameSync(tmp,output+".json");
}
process.on("SIGINT",()=>{stopping=true;for(const ws of sockets)ws.terminate();});
process.on("SIGTERM",()=>{stopping=true;for(const ws of sockets)ws.terminate();});
(async()=>{
 try{
  while(!stopping&&Date.now()<end&&experiment.cash>=100000){
   const current=[];
   for(const coin of COINS){
    if(stopping)break;
    try{const m=await market(coin);if(m)current.push(m);}catch(e){log({type:"discovery_error",coin,reason:String(e.message).slice(0,80)});}
    await sleep(300);
   }
   if(!current.length){await sleep(15000);continue;}
   const close=Math.min(...current.map(m=>m.closeAt)), group=current.filter(m=>m.closeAt===close);
   while(!stopping&&Date.now()<end&&Date.now()<close-120000)await sleep(Math.min(500,Math.max(1,close-120000-Date.now())));
   if(stopping||Date.now()>=end)break;
   await Promise.all(group.map(record));report();
   if(!stopping)await sleep(Math.max(500,close+1500-Date.now()));
  }
 }finally{report();fs.closeSync(fd);}
})().catch(()=>{process.exitCode=1;console.error("Research stopped; check local output files.");});
