"use strict";

// Only market data is relayed to the authenticated phone; the signed
// handshake and Kalshi key never leave this server.
function fixed(value, decimals, signed=false) {
  if(typeof value==="number"&&Number.isFinite(value))value=String(value);
  if(typeof value!=="string" || !/^-?\d+(\.\d+)?$/.test(value))
    throw Error("invalid fixed-point number");
  const neg=value.startsWith("-");
  if(neg&&!signed) throw Error("unexpected negative number");
  const [whole,fraction=""]=(neg?value.slice(1):value).split(".");
  if(fraction.length>decimals || whole.length>14) throw Error("invalid precision");
  const units=BigInt(whole)*10n**BigInt(decimals)+BigInt(fraction.padEnd(decimals,"0")||"0");
  return neg?-units:units;
}
function price(value) {
  const n=Number(fixed(value,4));
  if(n<=0 || n>=10000) throw Error("invalid price");
  return n;
}
function best(book) {
  let result=null;
  for(const [p,q] of book) if(q>0n && (result===null || p>result)) result=p;
  return result;
}
function decimal(n) {
  return n===null?null:(n/10000).toFixed(4);
}
class Orderbook {
  constructor(ticker,strictSequence=true) {
    this.ticker=ticker;
    this.strictSequence=strictSequence;
    this.seq=null;
    this.sid=null;
    this.books={yes:new Map(),no:new Map()};
  }
  apply(event) {
    if(!["orderbook_snapshot","orderbook_delta"].includes(event.type)) return null;
    const m=event.msg;
    if(!m || m.market_ticker!==this.ticker ||
      !Number.isSafeInteger(event.seq) || !Number.isSafeInteger(event.sid))
      throw Error("invalid orderbook event");
    if(this.seq!==null && (event.sid!==this.sid || (this.strictSequence?event.seq!==this.seq+1:event.seq<=this.seq)))
      throw Error("orderbook sequence gap");
    if(event.type==="orderbook_snapshot") {
      if(this.seq!==null) throw Error("unexpected replacement snapshot");
      // Build both sides first, swap only on success: a malformed second
      // side must not leave a half-applied book behind (seq is not
      // advanced on throw, so a caller continuing would trade on it).
      const next={yes:new Map(),no:new Map()};
      for(const side of ["yes","no"]) {
        // Kalshi omits this optional field when that side has no offers.
        // An omitted field is an empty book, never a fabricated quote.
        const rows=m[side+"_dollars_fp"]===undefined?[]:m[side+"_dollars_fp"];
        if(!Array.isArray(rows)) throw Error("invalid snapshot levels");
        const seen=new Set();
        for(const row of rows) {
          if(!Array.isArray(row)||row.length!==2) throw Error("invalid level");
          const rawP=Number(fixed(row[0],4));
          if(rawP<=0||rawP>=10000)continue; // non-executable boundary level
          const p=rawP,q=fixed(row[1],2);
          if(seen.has(p)) throw Error("duplicate level");
          seen.add(p);
          if(q>0n) next[side].set(p,q);
        }
      }
      this.books=next;
    } else {
      if(this.seq===null || !["yes","no"].includes(m.side)) throw Error("delta without snapshot");
      const book=this.books[m.side],p=price(m.price_dollars),q=(book.get(p)||0n)+fixed(m.delta_fp,2,true);
      if(q<0n) throw Error("negative book depth");
      if(q===0n) book.delete(p); else book.set(p,q);
    }
    this.seq=event.seq;this.sid=event.sid;
    const yesBid=best(this.books.yes),noBid=best(this.books.no);
    // Never infer a missing side or emit an internally crossed book.
    if(yesBid!==null && noBid!==null && yesBid+noBid>=10000)
      return {yes:null,no:null,seq:this.seq};
    return {yes:decimal(noBid===null?null:10000-noBid),
      no:decimal(yesBid===null?null:10000-yesBid),seq:this.seq};
  }
}

async function streamQuotes(req,res,ticker,headers,verifySession) {
  const WebSocket=require("ws");
  const book=new Orderbook(ticker);
  res.status(200);
  res.setHeader("Content-Type","application/x-ndjson; charset=utf-8");
  res.setHeader("Cache-Control","no-store, no-transform");
  res.setHeader("X-Accel-Buffering","no");
  res.flushHeaders?.();
  await new Promise(resolve=>{
    let done=false,ws,timer,heartbeat,previous=null;
    let upstreamAt=Date.now();
    const openedAt=upstreamAt;
    const finish=()=>{
      if(done)return;
      done=true;clearTimeout(timer);clearInterval(heartbeat);
      if(ws) ws.terminate();
      if(!res.writableEnded)res.end();
      resolve();
    };
    const emit=(event)=>{
      if(done)return;
      // If the phone or proxy cannot keep up, fail closed rather than
      // buffering old price changes and triggering on delayed history.
      if(!res.write(JSON.stringify(event)+"\n")) finish();
    };
    res.on("close",finish);
    timer=setTimeout(finish,240000);
    heartbeat=setInterval(()=>{
      try {verifySession();}catch {finish();return;}
      if(Date.now()-upstreamAt>20000 || (book.seq===null && Date.now()-openedAt>15000)){finish();return;}
      emit({type:"heartbeat",at:Date.now()});
    },5000);
    try {
      ws=new WebSocket("wss://external-api-ws.kalshi.com/trade-api/ws/v2",
        {headers,handshakeTimeout:7000,maxPayload:2*1024*1024,perMessageDeflate:false});
      ws.on("open",()=>{
        if(done)return;
        upstreamAt=Date.now();
        ws.send(JSON.stringify({id:1,cmd:"subscribe",
          params:{channels:["orderbook_delta"],market_ticker:ticker,update_interval_ms:0}}));
      });
      ws.on("ping",()=>{upstreamAt=Date.now();}); // ws automatically replies Pong
      ws.on("close",finish);
      ws.on("error",finish);
      ws.on("message",data=>{
        if(done)return;
        upstreamAt=Date.now();
        try {
          const event=JSON.parse(data.toString());
          if(event.type==="error") {finish();return;}
          const quote=book.apply(event);
          if(!quote)return;
          const signature=String(quote.yes)+":"+String(quote.no);
          if(signature===previous)return;
          previous=signature;
          // Exchange send timestamp is checked on the phone. Local receipt
          // alone cannot establish freshness after a backed-up connection.
          const exchangeAt=event.sending_ts_ms??event.msg.ts_ms;
          if(!Number.isSafeInteger(exchangeAt)) {finish();return;}
          emit({type:"quote",ticker,...quote,at:Date.now(),exchangeAt});
        } catch {finish();}
      });
    } catch {finish();}
  });
}
module.exports={Orderbook,streamQuotes};
