"use strict";
// Standalone entry point: same handler as the Vercel function, runnable on
// any always-on Node host (Render free, Oracle Always Free VM, home PC/Pi).
// Env vars (same names as Vercel): PASSWORD, KALSHI_API_ID, KALSHI_API_KEY,
// KALSHI_DAILY_BTC_ENABLED=true, KALSHI_PATTERN_LIVE_ENABLED as on Vercel.
// PORT is provided by Render; defaults to 3000 locally.
const http=require("node:http");
const handler=require("./api/kalshi");

function adapt(req,res,body){
  req.body=body;
  req.query=Object.fromEntries(new URL(req.url,"http://x").searchParams);
  res.status=(code)=>{res.statusCode=code;return res;};
  res.json=(obj)=>{
    if(!res.headersSent)res.setHeader("Content-Type","application/json");
    res.end(JSON.stringify(obj));return res;
  };
  res.flushHeaders=()=>{if(!res.headersSent)res.writeHead(res.statusCode||200);};
  return handler(req,res);
}

const server=http.createServer((req,res)=>{
  const chunks=[];let size=0;
  req.on("data",c=>{size+=c.length;if(size>1024*1024){req.destroy();return;}chunks.push(c);});
  req.on("end",()=>{
    const text=Buffer.concat(chunks).toString("utf8");
    let body=null;
    if(text){try{body=JSON.parse(text);}catch{body=text;}}
    Promise.resolve(adapt(req,res,body)).catch(()=>{
      if(!res.headersSent){res.statusCode=500;res.end(JSON.stringify({error:"INTERNAL"}));}
      else if(!res.writableEnded)res.end();
    });
  });
});
const port=Number(process.env.PORT)||3000;
server.listen(port,()=>console.log("kalshi bridge listening on",port));
module.exports={server,adapt};
