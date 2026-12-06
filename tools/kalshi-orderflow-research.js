"use strict";
// BTC final-minute reversal research. Paper by default; --live explicitly enables one-contract IOC testing.
// Usage: KALSHI_API_KEY_ID=... KALSHI_KEY_FILE=... node tools/kalshi-orderflow-research.js
const fs=require("node:fs"), crypto=require("node:crypto"), http=require("node:http");
const num=x=>x===null||x===undefined||x===""?NaN:Number(x);
const sum=xs=>xs.reduce((a,b)=>a+b,0);
const quantile=(xs,q)=>{const s=xs.filter(Number.isFinite).sort((a,b)=>a-b);return s.length?s[Math.floor(q*(s.length-1))]:NaN;};
function remainingAverage(strike,avg,count){
 if(![strike,avg,count].every(Number.isFinite)||!Number.isInteger(count)||count<1||count>=60)return NaN;
 return strike+(strike-avg)*count/(60-count);
}
function flow(trades,now,seconds){
 const rows=trades.filter(t=>t.at>now-seconds*1000&&t.at<=now);
 const buy=sum(rows.filter(t=>!t.sell).map(t=>t.qty));
 const sell=sum(rows.filter(t=>t.sell).map(t=>t.qty));
 return {buy,sell,total:buy+sell};
}
function depth(levels,low,high){
 return sum(levels.filter(([p,q])=>p>=low&&p<=high).map(([p,q])=>q));
}
const configurations=[];
for(const window of [1,3,5,10])
 for(const dominance of [.65,.75,.85,.90])
  for(const surge of [1.5,2,3,5])
   for(const depletion of [.15,.30,.50])
    for(const reach of [.5,1,1.5])
     configurations.push({id:configurations.length,window,dominance,surge,depletion,reach});
const primary={window:3,dominance:.75,surge:3,depletion:.30,reach:1};
function qualifies(f,c){
 const v=f.flows[c.window];
 return f.valid&&v.directionShare>=c.dominance&&v.surge>=c.surge&&
  f.depletion>=c.depletion&&f.distance<=c.reach*f.recentMove&&
  f.ask>=.10&&f.ask<=.30&&f.spread<=.03&&f.askSize>=1;
}
function selftest(){
 const a=require("node:assert/strict");
 a.equal(remainingAverage(54000,54001,30),53999);
 a.equal(remainingAverage(54000,53999,30),54001);
 a.ok(Number.isNaN(remainingAverage(54000,54001,60)));
 a.deepEqual(flow([{at:1000,qty:3,sell:true},{at:1500,qty:1,sell:false}],2000,1),{buy:1,sell:0,total:1});
 a.equal(depth([[10,3],[11,5],[12,6]],10,11),8);
 a.equal(configurations.length,576);
 const f={valid:true,flows:{3:{directionShare:.8,surge:4}},depletion:.4,distance:2,recentMove:3,ask:.2,spread:.02,askSize:1};
 a.equal(qualifies(f,primary),true);a.equal(qualifies({...f,spread:.05},primary),false);
 a.equal(qualifies({...f,valid:false},primary),false);
 console.log("order-flow self-test passed");
}
module.exports={remainingAverage,flow,depth,qualifies,configurations};
if(require.main===module&&process.argv.includes("--self-test"))selftest();
else if(require.main===module)main().catch(e=>{console.error("Research stopped:",e.message);process.exitCode=1;});
async function main(){
 const WebSocket=require("ws");
 const {Orderbook}=require("../lib/kalshi-quote-stream");
 const {createLive}=require("../lib/kalshi-orderflow-live");
 const id=process.env.KALSHI_API_KEY_ID||process.env.KALSHI_API_ID;
 const file=process.env.KALSHI_KEY_FILE;
 const pem=file?fs.readFileSync(file):process.env.KALSHI_API_KEY?.replace(/\\n/g,"\n");
 if(!id||!pem)throw Error("Set Kalshi key ID and private key locally");
 const key=crypto.createPrivateKey(pem);
 const hours=Number(process.env.ORDERFLOW_HOURS||24);
 if(!Number.isFinite(hours)||hours<=0||hours>24)throw Error("ORDERFLOW_HOURS must be 0–24");
 const prefix=process.env.ORDERFLOW_OUTPUT||"btc-orderflow-"+Date.now();
 const fd=fs.openSync(prefix+".ndjson","wx",0o600);
 let stopping=false,market=null,book=null,bookAt=0,bookSource=0,index=null,average=null,quote=null;
 let trades=[],depths=[],indexHistory=[],kalshiTrades=[],binanceAt=0,binanceStart=0,lastTradeId=null;
 let binance=null,kalshi=null,marketBusy=false,settleBusy=false,lastFeatures=null,lastReject=null,lastSignal=null;
 const sockets=new Set(),pending=new Map(),signals=new Map();
 const stats=configurations.map(c=>({...c,signals:0,wins:0,losses:0,pnl:0}));
 const baseline={signals:0,wins:0,losses:0,pnl:0};
 const log=(type,x={})=>fs.writeSync(fd,JSON.stringify({type,receivedAt:Date.now(),...x})+"\n");
 function report(){
  const data={mode:live.state.enabled?"live_one_contract":"paper_only",live:live.state,generatedAt:new Date().toISOString(),primary:baseline,variants:stats,pending:[...pending.keys()]};
  fs.writeFileSync(prefix+".json.tmp",JSON.stringify(data,null,2),{mode:0o600});
  fs.renameSync(prefix+".json.tmp",prefix+".json");
 }
 function headers(path,method="GET"){
  const ts=String(Date.now());
  return {"KALSHI-ACCESS-KEY":id,"KALSHI-ACCESS-TIMESTAMP":ts,
   "KALSHI-ACCESS-SIGNATURE":crypto.sign("sha256",Buffer.from(ts+method+path),{key,padding:crypto.constants.RSA_PKCS1_PSS_PADDING,saltLength:32}).toString("base64")};
 }
 async function get(path,params={}){
  const u=new URL("https://external-api.kalshi.com"+path);
  for(const [k,v] of Object.entries(params))u.searchParams.set(k,v);
  const r=await fetch(u,{headers:headers(path),signal:AbortSignal.timeout(8000)});
  if(!r.ok)throw Error("GET "+path+" "+r.status);return r.json();
 }
 async function post(path,body){
  const r=await fetch("https://external-api.kalshi.com"+path,{method:"POST",
   headers:{...headers(path,"POST"),"Content-Type":"application/json"},body:JSON.stringify(body),signal:AbortSignal.timeout(3000)});
  const text=await r.text();if(!r.ok)throw Error("POST "+r.status+" "+text.slice(0,500));
  return JSON.parse(text);
 }
 const live=createLive({enabled:process.argv.includes("--live"),apiKeyId:id,get,post,log});
 function connectBinance(){
  if(stopping)return;
  trades=[];depths=[];binanceAt=0;binanceStart=0;lastTradeId=null;
  // US users can configure the Binance.US public BTCUSD feed instead.
  const host=process.env.BINANCE_PUBLIC_WS||"wss://stream.binance.us:9443";
  const symbol=(process.env.BINANCE_SYMBOL||"btcusd").toLowerCase();
  const ws=new WebSocket(host+"/stream?streams="+symbol+"@aggTrade/"+symbol+"@depth20@100ms",{handshakeTimeout:8000});
  binance=ws;sockets.add(ws);
  ws.on("open",()=>{binanceStart=Date.now();log("binance_connected",{symbol});});
  ws.on("message",raw=>{
   if(stopping||ws!==binance)return;
   try{
    const d=JSON.parse(raw.toString()).data,now=Date.now();
    if(d.e==="aggTrade"){
     const at=num(d.T),qty=num(d.q),price=num(d.p),tradeId=num(d.a);
     if(![at,qty,price,tradeId].every(Number.isFinite)||qty<=0||price<=0||typeof d.m!=="boolean"||now-at< -1000||now-at>3000)return;
     if(lastTradeId!==null&&tradeId!==lastTradeId+1){log("binance_trade_gap",{lastTradeId,tradeId});trades=[];binanceStart=now;}
     lastTradeId=tradeId;
     trades.push({at,qty,price,sell:d.m});log("binance_trade",{sourceAt:at,trade:d});
    }else if(Array.isArray(d.bids)&&Array.isArray(d.asks)){
     const bids=d.bids.map(a=>a.map(Number)),asks=d.asks.map(a=>a.map(Number));
     if(!bids.length||!asks.length||bids.concat(asks).some(a=>!a.every(Number.isFinite))||bids[0][0]>=asks[0][0])return;
     const mid=(bids[0][0]+asks[0][0])/2;
     depths.push({at:now,bids,asks,mid});binanceAt=now;
     log("binance_depth",{snapshot:d});
    }
   }catch(e){log("binance_parse_error",{reason:e.message});}
  });
  ws.on("error",()=>ws.terminate());
  ws.on("close",()=>{sockets.delete(ws);if(ws===binance){binance=null;binanceAt=0;binanceStart=0;if(!stopping){log("binance_disconnected");setTimeout(connectBinance,2000);}}});
 }
 function connectKalshi(m){
  if(kalshi)kalshi.terminate();
  book=new Orderbook(m.ticker);bookAt=0;bookSource=0;index=null;average=null;quote=null;kalshiTrades=[];
  const ws=new WebSocket("wss://external-api-ws.kalshi.com/trade-api/ws/v2",{headers:headers("/trade-api/ws/v2"),handshakeTimeout:8000});
  kalshi=ws;sockets.add(ws);
  ws.on("open",()=>{
   let n=1;
   for(const channel of ["cfbenchmarks_value","cfbenchmarks_value_5hz"])
    ws.send(JSON.stringify({id:n++,cmd:"subscribe",params:{channels:[channel],index_ids:["BRTI"]}}));
   for(const channel of ["orderbook_delta","ticker","trade"])
    ws.send(JSON.stringify({id:n++,cmd:"subscribe",params:{channels:[channel],market_ticker:m.ticker}}));
  });
  ws.on("message",raw=>{
   if(stopping||ws!==kalshi||market?.ticker!==m.ticker)return;
   try{
    const e=JSON.parse(raw.toString()),d=e.msg||{},now=Date.now();
    log("kalshi_frame",{market:m.ticker,frame:e});
    if(e.type==="error"){log("kalshi_subscription_error",{frame:e});ws.terminate();return;}
    if(e.type==="cfbenchmarks_value_5hz"&&d.index_id==="BRTI"){
     const at=num(d.source_ts_ms),price=num(d.value_usd);
     if(Number.isFinite(at)&&Number.isFinite(price)&&price>0&&now-at>=-1000&&now-at<=2000&&(!index||at>index.at)){
      index={at,price};indexHistory.push(index);
     }
    }else if(e.type==="cfbenchmarks_value"&&d.index_id==="BRTI"){
     const a=d.last_60s_windowed_average_15min;
     if(a){const v=JSON.parse(d.data);average={at:num(v.time),value:num(a.value),count:num(a.window_size),start:num(a.window_start_ts_ms)};}
    }else if(e.type==="ticker"&&d.market_ticker===m.ticker){
     quote={at:num(d.ts_ms),yesBid:num(d.yes_bid_dollars),yesAsk:num(d.yes_ask_dollars),volume:num(d.volume_fp)};
    }else if(e.type==="trade"&&d.market_ticker===m.ticker){
     kalshiTrades.push({at:num(d.ts_ms),side:d.taker_outcome_side||d.taker_side,qty:num(d.count_fp)});
    }else if(e.type==="orderbook_snapshot"||e.type==="orderbook_delta"){
     if(book.apply(e)){bookAt=now;bookSource=num(e.sending_ts_ms??d.ts_ms);}
    }
   }catch(e){log("kalshi_invalid_feed",{reason:e.message});ws.terminate();}
  });
  ws.on("error",()=>ws.terminate());
  ws.on("close",()=>{sockets.delete(ws);if(ws===kalshi){kalshi=null;bookAt=0;bookSource=0;index=null;average=null;if(!stopping)log("kalshi_disconnected",{market:m.ticker});}});
 }
 async function discover(){
  if(stopping||marketBusy)return;marketBusy=true;
  try{
   const now=Date.now();
   if(market&&now<market.closeAt){if(!kalshi)connectKalshi(market);return;}
   const j=await get("/trade-api/v2/markets",{series_ticker:"KXBTC15M",status:"open",limit:100});
   const rows=(j.markets||[]).filter(m=>m.ticker?.startsWith("KXBTC15M-")&&Date.parse(m.close_time)>now&&Date.parse(m.close_time)-now<=900000);
   if(rows.length!==1){market=null;return;}
   if(stopping)return;
   const m=rows[0],strike=num(m.floor_strike),closeAt=Date.parse(m.close_time);
   if(!(strike>0)||!Number.isFinite(closeAt)){log("missing_strike",{ticker:m.ticker});market=null;return;}
   market={ticker:m.ticker,strike,closeAt,exchangeIndex:m.exchange_index};
   log("market",market);connectKalshi(market);
  }catch(e){log("discovery_error",{reason:e.message});}finally{marketBusy=false;}
 }
 function top(side){
  const own=book?.books[side],other=book?.books[side==="yes"?"no":"yes"];
  if(!own||!other)return null;
  const best=m=>{let b=null;for(const [p,q] of m)if(q>0n&&(b===null||p>b))b=p;return b;};
  const bid=best(own),opp=best(other);
  if(bid===null||opp===null)return null;
  return {bid:bid/10000,ask:(10000-opp)/10000,askSize:Number(other.get(opp))/100};
 }
 function evaluate(){
  if(stopping)return;
  const now=Date.now();
  trades=trades.filter(t=>t.at>now-65000);depths=depths.filter(t=>t.at>now-12000);
  indexHistory=indexHistory.filter(t=>t.at>now-900000);kalshiTrades=kalshiTrades.filter(t=>t.at>now-65000);
  if(!market)return;
  const left=market.closeAt-now;
  if(left<=0||left>60000)return;
  const fail=reason=>{lastReject={at:now,market:market.ticker,left,reason};log("reject",lastReject);};
  if(left<5000)return fail("too_late");
  if(!index||!average||!book||!kalshi||!binance||now-index.at>1200||now-index.at< -500||
   now-average.at>1800||now-average.at< -500||now-bookAt>1500||now-bookSource>2000||
   !Number.isFinite(bookSource)||bookSource>now+500||now-binanceAt>750||now-binanceStart<60000)
   return fail("stale_or_warming_feeds");
  // Reject an incomplete averaging window: no interpolation of missing settlement ticks.
  const expected=Math.round((average.at-(market.closeAt-60000))/1000);
  if(Math.abs(average.start-(market.closeAt-60000))>1000||average.count!==expected)
   return fail("incomplete_settlement_average");
  const required=remainingAverage(market.strike,average.value,average.count);
  if(!Number.isFinite(required))return fail("invalid_average");
  // Buy the losing side only if a move is still required.
  const side=index.price>required?"no":"yes",distance=Math.abs(index.price-required);
  const q=top(side);if(!q||q.ask<=q.bid||q.ask>1)return fail("invalid_book");
  const current=depths.at(-1),prior=depths.findLast(d=>d.at<=now-3000);
  if(!current||!prior||now-prior.at>4000)return fail("depth_history_missing");
  const horizon=60-average.count;
  // Empirical historical absolute displacement over comparable time; not a probability.
  const moves=[];
  let j=0;
  for(let i=0;i<indexHistory.length;i+=5){
   const a=indexHistory[i];
   while(j<indexHistory.length&&indexHistory[j].at<a.at+horizon*1000)j++;
   const b=indexHistory[j];
   if(b&&b.at-a.at<=horizon*1000+500&&b.at<now-10000)moves.push(Math.abs(b.price-a.price));
  }
  const recentMove=quantile(moves,.75);
  if(moves.length<20||!(recentMove>0))return fail("movement_history_missing");
  // Fixed overlapping price band; do not equate a shifted top-20 book with cancelled liquidity.
  const field=side==="no"?"bids":"asks";
  const a=current[field],b=prior[field];
  const low=Math.max(Math.min(...a.map(x=>x[0])),Math.min(...b.map(x=>x[0])));
  const high=Math.min(Math.max(...a.map(x=>x[0])),Math.max(...b.map(x=>x[0])));
  if(high<low)return fail("nonoverlapping_depth");
  const oldDepth=depth(b,low,high),newDepth=depth(a,low,high);
  if(!(oldDepth>0))return fail("missing_opposing_depth");
  const depletion=1-newDepth/oldDepth;
  const flows={};
  for(const w of [1,3,5,10,30]){
   const f=flow(trades,now,w),past=flow(trades,now-w*1000,60-w);
   const expectedRate=past.total/(60-w);
   flows[w]={...f,directionShare:f.total?(side==="no"?f.sell:f.buy)/f.total:0,
    surge:expectedRate>0?f.total/w/expectedRate:0};
  }
  const k=kalshiTrades.filter(t=>t.at>now-5000&&t.at<=now&&Number.isFinite(t.qty));
  const f={valid:true,side,market:market.ticker,left,strike:market.strike,index,average,required,distance,recentMove,
   depletion,oldDepth,newDepth,depthBand:[low,high],flows,kalshiFlow:{yes:sum(k.filter(t=>t.side==="yes").map(t=>t.qty)),no:sum(k.filter(t=>t.side==="no").map(t=>t.qty))},
   ask:q.ask,bid:q.bid,askSize:q.askSize,spread:q.ask-q.bid,quote,binanceMid:current.mid,
   // Exchange clocks and observed receipt times retained for replay.
   bookAt,bookSource,binanceAt};
  lastFeatures={...f,at:now};lastReject=null;log("features",f);
  let s=signals.get(market.ticker);
  if(!s){s=new Map();signals.set(market.ticker,s);}
  function record(id,c,st){
   if(s.has(id)||!qualifies(f,c))return;
   const fee=Math.ceil(7*q.ask*(1-q.ask))/100;
   const p={id,side,price:q.ask,fee,at:now,market:market.ticker};
   s.set(id,p);st.signals++;pending.set(market.ticker,market.closeAt);
   log("paper_signal",{...p,config:c,features:f});
   if(id==="primary"){
    lastSignal=p;console.log("SIGNAL",market.ticker,side,q.ask,"required",required,"distance",distance);
    const m=market;
    live.onSignal(m,p,()=>{
     const t=Date.now(),f=lastFeatures,current=top(p.side);
     return !stopping&&market?.ticker===m.ticker&&m.closeAt-t>=5000&&!!kalshi&&!!binance&&
      t-bookAt<=750&&t-bookSource<=1500&&t-binanceAt<=750&&!!f&&t-f.at<=750&&
      !lastReject&&f.market===m.ticker&&f.side===p.side&&qualifies(f,primary)&&
      !!current&&current.ask>=.10&&current.ask<=p.price&&current.ask-current.bid<=.03&&current.askSize>=1;
    });
   }
  }
  record("primary",primary,baseline);
  for(const c of configurations)record(c.id,c,stats[c.id]);
 }
 async function settle(){
  if(stopping||settleBusy)return;settleBusy=true;
  try{
   for(const [ticker,close] of pending){
    if(Date.now()<close+2000)continue;
    try{
     const m=(await get("/trade-api/v2/markets/"+encodeURIComponent(ticker))).market;
     if(!["yes","no"].includes(m?.result)||!["finalized","settled"].includes(m.status))continue;
     for(const p of signals.get(ticker)?.values()||[]){
      const st=p.id==="primary"?baseline:stats[p.id],win=p.side===m.result,pnl=(win?1:0)-p.price-p.fee;
      st[win?"wins":"losses"]++;st.pnl+=pnl;log("paper_settlement",{...p,result:m.result,win,pnl});
     }
     pending.delete(ticker);signals.delete(ticker);report();
    }catch(e){log("settlement_error",{ticker,reason:e.message});}
   }
   for(const ticker of signals.keys())if(ticker!==market?.ticker&&!pending.has(ticker))signals.delete(ticker);
  }finally{settleBusy=false;}
  await live.poll();
 }
 const dashboardPort=Number(process.env.ORDERFLOW_PORT||8765);
 if(!Number.isInteger(dashboardPort)||dashboardPort<1024||dashboardPort>65535)throw Error("Invalid dashboard port");
 const html='<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>BTC order flow research</title><style>body{font:16px system-ui;background:#10151e;color:#e7ecf4;padding:20px;max-width:1100px;margin:auto}h1,h2{font-weight:600}pre{white-space:pre-wrap;background:#1b2432;padding:12px;border-radius:8px;overflow-wrap:anywhere}small{color:#a5b4c8}</style><h1>BTC reversal research</h1><small>Local monitor • updates every 500 ms • see mode below</small><h2>Feed status and primary result</h2><pre id="status"></pre><h2>Real order status</h2><pre id="live"></pre><h2>Latest signal / rejection</h2><pre id="decision"></pre><h2>Current computed features</h2><pre id="features"></pre><h2>Binance top 20 bids and asks</h2><pre id="depth"></pre><h2>Kalshi order book</h2><pre id="kalshi"></pre><script>const show=(id,x)=>document.getElementById(id).textContent=JSON.stringify(x,null,2);async function update(){try{const r=await fetch("/status",{cache:"no-store"});if(!r.ok)throw Error("HTTP "+r.status);const s=await r.json();show("status",s.status);show("live",s.live);show("decision",s.decision);show("features",s.features);show("depth",s.depth);show("kalshi",s.kalshi);}catch(e){show("status",{error:String(e)});}finally{setTimeout(update,500);}}update();</script>';
 const dashboard=http.createServer((req,res)=>{
  res.setHeader("Cache-Control","no-store");
  if(req.method!=="GET"){res.writeHead(405);return res.end();}
  if(req.url==="/"){res.setHeader("Content-Type","text/html; charset=utf-8");return res.end(html);}
  if(req.url!=="/status"){res.writeHead(404);return res.end();}
  const levels=side=>Array.from(book?.books[side]||[],([p,q])=>[p/10000,Number(q)/100]).sort((a,b)=>b[0]-a[0]);
  res.setHeader("Content-Type","application/json");
  return res.end(JSON.stringify({status:{market,mode:live.state.enabled?"live_one_contract":"paper_only",binanceConnected:!!binance,kalshiConnected:!!kalshi,
   index,average,quote,primary:baseline,pending:pending.size,variants:configurations.length},
   live:live.state,decision:{lastReject,lastSignal},features:lastFeatures,depth:depths.at(-1)||null,
   kalshi:{yesBids:levels("yes"),noBids:levels("no"),bookAt,bookSource}}));
 });
 await new Promise((resolve,reject)=>{dashboard.once("error",reject);dashboard.listen(dashboardPort,"127.0.0.1",resolve);});
 console.log("Local paper dashboard: http://127.0.0.1:"+dashboardPort);
 const end=Date.now()+hours*3600000;
 function stop(){stopping=true;for(const s of sockets)s.terminate();}
 process.once("SIGINT",stop);process.once("SIGTERM",stop);
 log("start",{hours,primary,variants:configurations.length,mode:live.state.enabled?"live_one_contract":"paper_only"});
 connectBinance();await discover();
 const timers=[setInterval(discover,3000),setInterval(evaluate,200),setInterval(settle,15000),
  setInterval(()=>{report();console.log("PAPER",baseline,"pending",pending.size,"market",market?.ticker||"waiting");},30000)];
 try{while(!stopping&&Date.now()<end)await new Promise(r=>setTimeout(r,250));}
 finally{stop();dashboard.close();timers.forEach(clearInterval);while(marketBusy||settleBusy)await new Promise(r=>setTimeout(r,50));await live.drain();report();log("end",{unsettled:[...pending.keys()]});fs.closeSync(fd);}
}
