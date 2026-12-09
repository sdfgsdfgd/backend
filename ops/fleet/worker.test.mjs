import test from "node:test";
import assert from "node:assert/strict";
import {Fleet} from "./worker.mjs";

test("only the current holder renews; simultaneous claim, expiry, return and IP change preserve identity", async t => {
    const records=new Map();
    let gate=Promise.resolve();
    const ctx={storage:{get:async k=>structuredClone(records.get(k)),put:async(k,v)=>records.set(k,structuredClone(v))},
        blockConcurrencyWhile:fn=>{const next=gate.then(fn);gate=next.catch(()=>{});return next;}};
    const admin="a".repeat(64);
    const fleet=new Fleet(ctx,{FLEET_ADMIN:admin});
    let now=10_000;
    t.mock.method(Date,"now",()=>now);
    async function call(action,body,token,ip="192.0.2.10"){
        const result=await fleet.fetch(new Request("https://example.test/__fleet/"+action,{
            method:"POST",headers:{Authorization:"Bearer "+token,"CF-Connecting-IP":ip},body:JSON.stringify(body)}));
        return {status:result.status,...await result.json()};
    }
    async function join(name,letter){
        const id=crypto.randomUUID(),token=letter.repeat(64);
        const key="ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI";
        const ticket=await call("ticket",{id,name,ssh_host:"192.0.2.8",ssh_user:"x",login_key:key+letter.repeat(43),
            host_key:key+letter.toUpperCase().repeat(43),eligible:true},admin);
        assert.equal(ticket.status,200);
        assert.equal((await call("join",{id,token},ticket.ticket)).status,200);
        assert.equal((await call("join",{id,token},token)).status,200);
        return {id,token};
    }
    const a=await join("West","b"),b=await join("East","c");
    const beat=(n,ip)=>call("beat",{id:n.id,ready:true,claim:true},n.token,ip);
    const [first,other]=await Promise.all([beat(a),beat(b)]);
    assert.equal(first.owner,a.id);assert.equal(other.owner,a.id);
    assert.equal(other.snapshot.nodes.filter(n=>n.primary).length,1);
    assert.equal(first.snapshot.nodes.find(n=>n.id===a.id).ip_changed,false);
    now+=5000;
    assert.equal((await beat(a)).snapshot.nodes.find(n=>n.id===a.id).ip_since_ms,10_000);
    now+=16000;
    const promoted=await beat(b,"198.51.100.4");
    assert.equal(promoted.owner,b.id);assert.equal(promoted.term,first.term+1);
    assert.deepEqual(promoted.snapshot.nodes.find(n=>n.id===a.id).online,false);
    const changed=promoted.snapshot.nodes.find(n=>n.id===b.id);
    assert.equal(changed.ip_since_ms,now);assert.equal(changed.ip_changed,true);
    assert.equal((await beat(a)).owner,b.id);
    await call("release",{id:a.id,term:first.term},a.token);
    assert.equal((await beat(b,"198.51.100.4")).owner,b.id);
    assert.equal((await call("snapshot",{},b.token)).status,400);
    assert.equal((await call("beat",{id:b.id,claim:true,ready:true},a.token)).status,403);
});
