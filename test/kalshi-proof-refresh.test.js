"use strict";
// Live 2027-01-02 07:41 ET: session refreshed in-chain, stream
// dropped, re-arm carried the pre-refresh market proof, server
// 409 PATTERN_NOT_MATCHED, phone stopped the run. Proofs must bind
// to the session chain (scope+authAt), not the exact token.
process.env.PASSWORD="test-password";
const test=require("node:test"),assert=require("node:assert/strict");
const {patternProof,readPatternProof}=require("../api/kalshi")._test;
function req(authAt,issuedAt,scope="kalshi-orders-v1"){
  const payload=Buffer.from(JSON.stringify({scope,issuedAt,expiresAt:issuedAt+3600000,authAt})).toString("base64url");
  return {headers:{authorization:"Bearer "+payload+".sig"}};
}
test("proof issued before in-chain refresh verifies after it (disconnect re-arm after lock)",()=>{
  const before=req(1000000,1000000),after=req(1000000,1000000+6*3600000);
  const proof=patternProof(before,"market",{ticker:"KXBTC15M-27JAN020745-45"});
  assert.equal(readPatternProof(after,proof,"market")?.ticker,"KXBTC15M-27JAN020745-45");
  assert.equal(readPatternProof(before,proof,"market")?.ticker,"KXBTC15M-27JAN020745-45");
});
test("proof from a different session chain is still rejected",()=>{
  const proof=patternProof(req(1000000,1000000),"market",{ticker:"KXBTC15M-X"});
  assert.equal(readPatternProof(req(2000000,2000000),proof,"market"),null);
  assert.equal(readPatternProof(req(1000000,1000000,"other-scope"),proof,"market"),null);
});
test("kind mismatch and tampering still rejected",()=>{
  const r=req(1000000,1000000);
  const proof=patternProof(r,"market",{ticker:"KXBTC15M-X"});
  assert.equal(readPatternProof(r,proof,"receipt"),null);
  assert.equal(readPatternProof(r,proof.slice(0,-2)+"AA","market"),null);
});
test("unparseable token falls back to exact-token binding",()=>{
  const a={headers:{authorization:"Bearer not-a-token-aaaaaaaaaaaa"}};
  const b={headers:{authorization:"Bearer not-a-token-bbbbbbbbbbbb"}};
  const proof=patternProof(a,"market",{ticker:"KXBTC15M-X"});
  assert.equal(readPatternProof(a,proof,"market")?.ticker,"KXBTC15M-X");
  assert.equal(readPatternProof(b,proof,"market"),null);
});
