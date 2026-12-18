"use strict";
const test=require("node:test"),assert=require("node:assert/strict");
const {Orderbook}=require("../lib/kalshi-quote-stream");
const t="KXBTC15M-TEST";
const snap=(seq,yes,no,sid=7)=>({type:"orderbook_snapshot",sid,seq,msg:{market_ticker:t,yes_dollars_fp:yes,no_dollars_fp:no}});
const delta=(seq,side,price,amount,sid=7)=>({type:"orderbook_delta",sid,seq,msg:{market_ticker:t,side,price_dollars:price,delta_fp:amount}});

test("asks are 100 minus the opposite best bid; missing side stays missing",()=>{
 const b=new Orderbook(t,false);
 // YES bid 40, NO bid 55 -> YES ask 45, NO ask 60.
 assert.deepEqual(b.apply(snap(1,[["0.40","10.00"]],[["0.55","3.00"]])),{yes:"0.4500",no:"0.6000",seq:1});
 const c=new Orderbook(t,false);
 assert.deepEqual(c.apply(snap(1,[["0.40","10.00"]],[])),{yes:null,no:"0.6000",seq:1});
});

test("deltas add, remove at zero, and reject negative depth without mutating",()=>{
 const b=new Orderbook(t,false);
 b.apply(snap(1,[["0.40","10.00"],["0.39","5.00"]],[["0.55","3.00"]]));
 assert.equal(b.apply(delta(2,"yes","0.40","-10.00")).no,"0.6100");
 assert.throws(()=>b.apply(delta(3,"yes","0.39","-6.00")),/negative book depth/);
 // Failed delta did not advance seq or change the book.
 assert.equal(b.apply(delta(3,"no","0.55","-3.00")).yes,null);
});

test("delta before snapshot and sequence gaps fail closed",()=>{
 const b=new Orderbook(t);
 assert.throws(()=>b.apply(delta(1,"yes","0.40","1.00")),/delta without snapshot/);
 b.apply(snap(5,[["0.40","1.00"]],[]));
 assert.throws(()=>b.apply(delta(7,"yes","0.40","1.00")),/sequence gap/);
 assert.throws(()=>b.apply(delta(6,"yes","0.40","1.00",8)),/sequence gap/);
});

test("malformed snapshot is atomic: no half-applied book, seq not advanced",()=>{
 const b=new Orderbook(t,false);
 assert.throws(()=>b.apply(snap(1,[["0.40","10.00"]],[["not-a-price","1.00"]])),/invalid fixed-point/);
 assert.equal(b.seq,null);
 assert.equal(b.books.yes.size,0);
 // A clean retry of the same snapshot applies normally.
 assert.equal(b.apply(snap(1,[["0.40","10.00"]],[["0.55","1.00"]])).yes,"0.4500");
});

test("duplicate snapshot levels are rejected even at zero quantity",()=>{
 const b=new Orderbook(t,false);
 assert.throws(()=>b.apply(snap(1,[["0.40","0.00"],["0.40","1.00"]],[])),/duplicate level/);
});

test("crossed or locked book withholds both asks instead of emitting them",()=>{
 const b=new Orderbook(t,false);
 assert.deepEqual(b.apply(snap(1,[["0.60","1.00"]],[["0.50","1.00"]])),{yes:null,no:null,seq:1});
 // Book state is retained: removing the crossing level uncrosses it.
 assert.equal(b.apply(delta(2,"no","0.50","-1.00")).no,"0.4000");
});
