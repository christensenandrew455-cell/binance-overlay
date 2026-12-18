const test=require("node:test");const assert=require("node:assert/strict");
const handler=require("../api/kalshi");const {startSession,startHistorySession}=require("../api/device-auth");
async function call(body,token){let status,data;const res={setHeader(){},status(n){status=n;return this},json(x){data=x;return this}};await handler({method:"POST",headers:token?{authorization:"Bearer "+token}:{},body},res);return{status,data}}
test("index history requires dedicated password-protected read-only scope",async()=>{
 process.env.PASSWORD="test-index-history-only";
 process.env.KALSHI_API_KEY="test-history-key-material";
 const pub=startHistorySession().sessionToken;
 const hour=Math.floor(Date.now()/3600000)*3600-3600;
 assert.equal((await call({action:"index_history_hour",id:"BRTI",hour},pub)).status,403);
 assert.equal((await call({action:"index_history_session",password:"wrong"})).status,401);
 const t=(await call({action:"index_history_session",password:process.env.PASSWORD})).data.sessionToken;
 assert.equal((await call({action:"index_history_hour",id:"invalid",hour},t)).status,400);
 assert.equal((await call({action:"index_history_hour",id:"BRTI",hour:hour+1},t)).status,400);
 assert.equal((await call({action:"history_get",path:"/historical/cutoff"},t)).status,403);
});
