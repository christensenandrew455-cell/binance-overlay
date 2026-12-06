const test=require("node:test");
const assert=require("node:assert/strict");
const {Orderbook}=require("../lib/kalshi-quote-stream");
const ticker="KXBTC15M-TEST";
const snapshot=(yes,no,seq=2)=>({type:"orderbook_snapshot",sid:1,seq,
  msg:{market_ticker:ticker,yes_dollars_fp:yes,no_dollars_fp:no}});
const delta=(side,p,q,seq)=>({type:"orderbook_delta",sid:1,seq,
  msg:{market_ticker:ticker,side,price_dollars:p,delta_fp:q}});
test("opposite best bid determines executable YES and NO asks",()=>{
  const b=new Orderbook(ticker);
  assert.deepEqual(b.apply(snapshot([["0.4900","10.00"]],[["0.5000","5.00"]])),
    {yes:"0.5000",no:"0.5100",seq:2});
  b.apply(delta("no","0.4000","2.00",3));
  assert.deepEqual(b.apply(delta("no","0.5000","-5.00",4)),
    {yes:"0.6000",no:"0.5100",seq:4});
});
test("NO ask follows YES bids and empty book is not a zero price",()=>{
  const b=new Orderbook(ticker);
  assert.equal(b.apply(snapshot([["0.5000","3.00"]],[])).no,"0.5000");
  assert.equal(b.apply(delta("yes","0.4000","5.00",3)).yes,null);
  assert.equal(b.apply(delta("yes","0.5000","-3.00",4)).no,"0.6000");
});
test("sequence gap and delta before snapshot invalidate the stream",()=>{
  const b=new Orderbook(ticker);
  assert.throws(()=>b.apply(delta("yes","0.4000","3.00",2)));
  b.apply(snapshot([],[]));
  assert.throws(()=>b.apply(delta("yes","0.4000","3.00",4)),/sequence gap/);
});
test("crossed book and negative quantities fail closed",()=>{
  const b=new Orderbook(ticker);
  assert.deepEqual(b.apply(snapshot([["0.6000","2.00"]],[["0.4000","2.00"]])),
    {yes:null,no:null,seq:2});
  assert.throws(()=>b.apply(delta("yes","0.6000","-3.00",3)),/negative/);
});

test("optional snapshot fields mean empty sides; invalid arrays still fail closed",()=>{
 const b=new Orderbook(ticker);
 const one=snapshot([["0.9990","10.00"]],[]);
 delete one.msg.no_dollars_fp;
 assert.deepEqual(b.apply(one),{yes:null,no:"0.0010",seq:2});
 const empty=snapshot([],[]);
 delete empty.msg.no_dollars_fp;delete empty.msg.yes_dollars_fp;
 assert.deepEqual(new Orderbook(ticker).apply(empty),{yes:null,no:null,seq:2});
 assert.throws(()=>new Orderbook(ticker).apply(snapshot([],{})),/invalid snapshot levels/);
});
